package com.qiaoyujoe.vpnhelper

import android.net.Network
import android.net.VpnService
import android.util.Base64
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * Local SOCKS5 server fed by hev-socks5-tunnel.
 * - Sniffs TLS SNI / HTTP Host on first payload to restore domain names for Charles
 * - Forwards TCP via HTTP CONNECT, SOCKS5, or direct TCP passthrough
 * - Relays UDP (DNS) and optionally drops UDP:443 (QUIC) to force TCP fallback
 */
class LocalSocksProxy(
    private val vpnService: VpnService,
    private val networkProvider: () -> Network?,
    private val localPassword: String
) : Closeable {

    private val server = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = server.localPort
    private val pool: ExecutorService = Executors.newCachedThreadPool()
    @Volatile private var closed = false

    init {
        pool.execute { acceptLoop() }
    }

    private fun acceptLoop() {
        while (!closed) {
            try {
                val client = server.accept()
                pool.execute { handleClient(client) }
            } catch (_: Exception) {
                if (!closed) break
            }
        }
    }

    private fun handleClient(client: Socket) {
        var counted = false
        try {
            client.soTimeout = 15_000
            val inp = BufferedInputStream(client.getInputStream())
            val out = BufferedOutputStream(client.getOutputStream())

            // 1. SOCKS5 Greeting
            val ver = inp.read()
            if (ver != 0x05) return
            val nMethods = inp.read()
            if (nMethods <= 0) return
            val methods = ByteArray(nMethods)
            readFully(inp, methods)
            if (methods.none { it.toInt() == 0x02 }) {
                out.write(byteArrayOf(0x05, 0xFF.toByte()))
                out.flush()
                return
            }
            out.write(byteArrayOf(0x05, 0x02))
            out.flush()

            // 2. Username/Password auth (RFC 1929)
            val authVer = inp.read()
            if (authVer != 0x01) return
            val uLen = inp.read()
            val uBytes = ByteArray(uLen.coerceAtLeast(0))
            readFully(inp, uBytes)
            val pLen = inp.read()
            val pBytes = ByteArray(pLen.coerceAtLeast(0))
            readFully(inp, pBytes)
            val pass = String(pBytes, StandardCharsets.UTF_8)
            if (pass != localPassword) {
                out.write(byteArrayOf(0x01, 0x01))
                out.flush()
                return
            }
            out.write(byteArrayOf(0x01, 0x00))
            out.flush()

            // 3. SOCKS5 Request
            val rVer = inp.read()
            val cmd = inp.read()
            inp.read() // rsv
            val atyp = inp.read()
            if (rVer != 0x05) return

            val dstHost = readAddress(inp, atyp) ?: return
            val pHi = inp.read()
            val pLo = inp.read()
            if (pHi < 0 || pLo < 0) return
            val dstPort = (pHi shl 8) or pLo

            when (cmd) {
                0x01 -> {
                    // TCP CONNECT
                    AppState.activeConnections.incrementAndGet()
                    counted = true
                    handleTcpConnect(client, inp, out, dstHost, dstPort)
                }
                0x03 -> {
                    // UDP ASSOCIATE
                    handleUdpAssociate(client, inp, out)
                }
                else -> {
                    sendSocksReply(out, 0x07)
                }
            }
        } catch (_: Exception) {
        } finally {
            if (counted) AppState.activeConnections.decrementAndGet()
            try { client.close() } catch (_: Exception) {}
        }
    }

    private fun handleTcpConnect(
        client: Socket,
        inp: InputStream,
        out: OutputStream,
        rawHost: String,
        dstPort: Int
    ) {
        // Reply success early so the client sends its first packet (TLS ClientHello / HTTP)
        sendSocksReply(out, 0x00)

        val firstBuf = ByteArray(4096)
        var firstLen = 0
        val settings = AppState.settings
        val profile = settings.activeProfile()

        if (settings.sniSniff && profile.mode != ProxyMode.TCP) {
            try {
                client.soTimeout = 150
                val n = inp.read(firstBuf)
                if (n > 0) firstLen = n
            } catch (_: SocketTimeoutException) {
                // Server-speaks-first protocols (e.g. SSH/SMTP): proceed without initial payload
            }
        }
        client.soTimeout = 0

        val sniffed = if (firstLen > 0) TlsSniffer.sniff(firstBuf, firstLen) else TlsSniffer.SniffResult(null, "TCP")
        val targetHost = sniffed.host ?: rawHost
        val bypassed = profile.mode == ProxyMode.TCP || AppState.matchesBypass(targetHost, rawHost)

        val upstream = createProtectedSocket()
        try {
            upstream.soTimeout = 10_000
            if (bypassed && profile.mode != ProxyMode.TCP) {
                upstream.connect(InetSocketAddress(rawHost, dstPort), 8_000)
                if (firstLen > 0) {
                    upstream.getOutputStream().write(firstBuf, 0, firstLen)
                    upstream.getOutputStream().flush()
                }
                upstream.soTimeout = 0
                relayBidirectional(inp, out, upstream)
                return
            }

            // Connect to configured target (Charles / SOCKS5 / TCP target)
            upstream.connect(InetSocketAddress(profile.host, profile.port), 8_000)
            val upOut = BufferedOutputStream(upstream.getOutputStream())
            val upIn = BufferedInputStream(upstream.getInputStream())

            when (profile.mode) {
                ProxyMode.TCP -> {
                    // Pure TCP passthrough
                }
                ProxyMode.HTTP -> {
                    val req = StringBuilder()
                    val authority = if (targetHost.contains(":")) "[$targetHost]:$dstPort" else "$targetHost:$dstPort"
                    req.append("CONNECT ").append(authority).append(" HTTP/1.1\r\n")
                    req.append("Host: ").append(authority).append("\r\n")
                    if (profile.hasAuth) {
                        val token = Base64.encodeToString(
                            "${profile.username}:${profile.password}".toByteArray(StandardCharsets.UTF_8),
                            Base64.NO_WRAP
                        )
                        req.append("Proxy-Authorization: Basic ").append(token).append("\r\n")
                    }
                    req.append("\r\n")
                    upOut.write(req.toString().toByteArray(StandardCharsets.US_ASCII))
                    upOut.flush()

                    val status = readHttpStatusAndHeaders(upIn)
                    if (!status.contains(" 200")) {
                        val reason = when {
                            status.contains(" 407") -> "代理鉴权失败 (407)"
                            status.contains(" 403") -> "代理拒绝连接 (403 · 检查 Access Control)"
                            else -> "代理握手失败 ($status)"
                        }
                        AppState.recordDiag("$targetHost:$dstPort", reason, "ERR", DiagState.FAIL)
                        return
                    }
                    if (firstLen > 0) {
                        upOut.write(firstBuf, 0, firstLen)
                        upOut.flush()
                    }
                    upstream.soTimeout = 0
                    relayStreams(inp, out, upIn, upOut, upstream)
                    return
                }
                ProxyMode.SOCKS5 -> {
                    socks5UpstreamHandshake(upIn, upOut, profile, targetHost, dstPort)
                }
            }

            if (firstLen > 0) {
                upOut.write(firstBuf, 0, firstLen)
                upOut.flush()
            }
            upstream.soTimeout = 0
            relayStreams(inp, out, upIn, upOut, upstream)
        } catch (e: Exception) {
            val msg = e.message ?: e.javaClass.simpleName
            val classified = when {
                msg.contains("ECONNREFUSED", true) -> "端口被拒绝 · 检查代理是否开启"
                msg.contains("timeout", true) || msg.contains("timed out", true) -> "连接超时 · 检查同局域网与防火墙"
                msg.contains("EOF", true) || msg.contains("reset", true) -> "连接中断 · 可能为证书不受信任或 SSL Pinning"
                else -> msg
            }
            AppState.recordDiag("$targetHost:$dstPort", classified, "ERR", DiagState.FAIL)
        } finally {
            try { upstream.close() } catch (_: Exception) {}
        }
    }

    private fun socks5UpstreamHandshake(
        upIn: InputStream,
        upOut: OutputStream,
        profile: ProxyProfile,
        host: String,
        port: Int
    ) {
        if (profile.hasAuth) {
            upOut.write(byteArrayOf(0x05, 0x02, 0x00, 0x02))
        } else {
            upOut.write(byteArrayOf(0x05, 0x01, 0x00))
        }
        upOut.flush()
        val v = upIn.read()
        val m = upIn.read()
        if (v != 0x05 || m == 0xFF) throw IllegalStateException("SOCKS5 握手被拒绝")
        if (m == 0x02) {
            val u = profile.username.toByteArray(StandardCharsets.UTF_8)
            val p = profile.password.toByteArray(StandardCharsets.UTF_8)
            upOut.write(byteArrayOf(0x01, u.size.toByte()))
            upOut.write(u)
            upOut.write(byteArrayOf(p.size.toByte()))
            upOut.write(p)
            upOut.flush()
            if (upIn.read() != 0x01 || upIn.read() != 0x00) {
                throw IllegalStateException("SOCKS5 账号密码错误")
            }
        }
        val hostBytes = host.toByteArray(StandardCharsets.US_ASCII)
        upOut.write(byteArrayOf(0x05, 0x01, 0x00, 0x03, hostBytes.size.toByte()))
        upOut.write(hostBytes)
        upOut.write(byteArrayOf(((port ushr 8) and 0xFF).toByte(), (port and 0xFF).toByte()))
        upOut.flush()

        val rv = upIn.read()
        val rep = upIn.read()
        upIn.read()
        val atyp = upIn.read()
        readAddress(upIn, atyp)
        upIn.read(); upIn.read()
        if (rv != 0x05 || rep != 0x00) {
            throw IllegalStateException("SOCKS5 CONNECT 失败 (rep=$rep)")
        }
    }

    private fun handleUdpAssociate(client: Socket, inp: InputStream, out: OutputStream) {
        val relay = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        val upstreamUdp = DatagramSocket()
        vpnService.protect(upstreamUdp)
        val localPort = relay.localPort
        val addr = InetAddress.getByName("127.0.0.1").address
        out.write(
            byteArrayOf(
                0x05, 0x00, 0x00, 0x01,
                addr[0], addr[1], addr[2], addr[3],
                ((localPort ushr 8) and 0xFF).toByte(),
                (localPort and 0xFF).toByte()
            )
        )
        out.flush()

        val clientEndpoint = AtomicReference<InetSocketAddress?>(null)
        val t = pool.submit {
            val buf = ByteArray(4096)
            val pkt = DatagramPacket(buf, buf.size)
            while (!closed && !relay.isClosed && !client.isClosed) {
                try {
                    relay.receive(pkt)
                    clientEndpoint.set(InetSocketAddress(pkt.address, pkt.port))
                    val len = pkt.length
                    if (len < 10) continue
                    val frag = buf[2].toInt() and 0xFF
                    if (frag != 0) continue
                    val atyp = buf[3].toInt() and 0xFF
                    var off = 4
                    val dstAddr: InetAddress = when (atyp) {
                        0x01 -> {
                            if (off + 4 > len) continue
                            val a = InetAddress.getByAddress(buf.copyOfRange(off, off + 4))
                            off += 4
                            a
                        }
                        0x04 -> {
                            if (off + 16 > len) continue
                            val a = InetAddress.getByAddress(buf.copyOfRange(off, off + 16))
                            off += 16
                            a
                        }
                        0x03 -> {
                            val dLen = buf[off++].toInt() and 0xFF
                            if (off + dLen > len) continue
                            val host = String(buf, off, dLen, StandardCharsets.US_ASCII)
                            off += dLen
                            InetAddress.getByName(host)
                        }
                        else -> continue
                    }
                    if (off + 2 > len) continue
                    val dstPort = ((buf[off].toInt() and 0xFF) shl 8) or (buf[off + 1].toInt() and 0xFF)
                    off += 2

                    // Block QUIC (UDP 443) when enabled to force TCP HTTPS fallback
                    if (dstPort == 443 && AppState.settings.blockQuic) {
                        AppState.blockedQuicCount.incrementAndGet()
                        continue
                    }

                    val payloadLen = len - off
                    if (payloadLen <= 0) continue
                    upstreamUdp.send(DatagramPacket(buf, off, payloadLen, dstAddr, dstPort))
                } catch (_: Exception) {
                    break
                }
            }
        }

        val r = pool.submit {
            val buf = ByteArray(4096)
            val pkt = DatagramPacket(buf, buf.size)
            while (!closed && !upstreamUdp.isClosed && !client.isClosed) {
                try {
                    upstreamUdp.receive(pkt)
                    val ep = clientEndpoint.get() ?: continue
                    val srcAddr = pkt.address
                    val atyp = if (srcAddr is Inet6Address) 0x04 else 0x01
                    val addrBytes = srcAddr.address
                    val headerLen = 4 + addrBytes.size + 2
                    val outBuf = ByteArray(headerLen + pkt.length)
                    outBuf[0] = 0x00; outBuf[1] = 0x00; outBuf[2] = 0x00; outBuf[3] = atyp.toByte()
                    System.arraycopy(addrBytes, 0, outBuf, 4, addrBytes.size)
                    val sp = pkt.port
                    outBuf[4 + addrBytes.size] = ((sp ushr 8) and 0xFF).toByte()
                    outBuf[5 + addrBytes.size] = (sp and 0xFF).toByte()
                    System.arraycopy(pkt.data, pkt.offset, outBuf, headerLen, pkt.length)
                    relay.send(DatagramPacket(outBuf, outBuf.size, ep))
                } catch (_: Exception) {
                    break
                }
            }
        }

        try {
            // Keep UDP association alive until TCP control channel closes
            val sink = ByteArray(64)
            while (inp.read(sink) != -1 && !closed) {
                // ignore
            }
        } catch (_: Exception) {
        } finally {
            try { relay.close() } catch (_: Exception) {}
            try { upstreamUdp.close() } catch (_: Exception) {}
            t.cancel(true)
            r.cancel(true)
        }
    }

    private fun createProtectedSocket(): Socket {
        val sock = Socket()
        vpnService.protect(sock)
        networkProvider()?.let { net ->
            try { net.bindSocket(sock) } catch (_: Exception) {}
        }
        return sock
    }

    private fun relayBidirectional(cIn: InputStream, cOut: OutputStream, upstream: Socket) {
        relayStreams(cIn, cOut, upstream.getInputStream(), upstream.getOutputStream(), upstream)
    }

    private fun relayStreams(cIn: InputStream, cOut: OutputStream, uIn: InputStream, uOut: OutputStream, upstream: Socket) {
        val up = pool.submit {
            val buf = ByteArray(16384)
            try {
                while (!closed) {
                    val n = cIn.read(buf)
                    if (n <= 0) break
                    uOut.write(buf, 0, n)
                    uOut.flush()
                }
            } catch (_: Exception) {
            } finally {
                try { upstream.shutdownOutput() } catch (_: Exception) {}
            }
        }
        val downBuf = ByteArray(16384)
        try {
            while (!closed) {
                val n = uIn.read(downBuf)
                if (n <= 0) break
                cOut.write(downBuf, 0, n)
                cOut.flush()
            }
        } catch (_: Exception) {
        } finally {
            up.cancel(true)
        }
    }

    private fun sendSocksReply(out: OutputStream, rep: Int) {
        out.write(byteArrayOf(0x05, rep.toByte(), 0x00, 0x01, 0, 0, 0, 0, 0, 0))
        out.flush()
    }

    private fun readAddress(inp: InputStream, atyp: Int): String? = when (atyp) {
        0x01 -> {
            val b = ByteArray(4)
            readFully(inp, b)
            InetAddress.getByAddress(b).hostAddress
        }
        0x04 -> {
            val b = ByteArray(16)
            readFully(inp, b)
            InetAddress.getByAddress(b).hostAddress
        }
        0x03 -> {
            val len = inp.read()
            if (len <= 0) null else {
                val b = ByteArray(len)
                readFully(inp, b)
                String(b, StandardCharsets.US_ASCII)
            }
        }
        else -> null
    }

    private fun readHttpStatusAndHeaders(inp: InputStream): String {
        val headerBytes = ByteArrayOutputStream(256)
        var state = 0
        while (headerBytes.size() < 8192) {
            val b = inp.read()
            if (b < 0) throw EOFException("代理无响应")
            headerBytes.write(b)
            state = when {
                b == '\r'.code && (state == 0 || state == 2) -> state + 1
                b == '\n'.code && (state == 1 || state == 3) -> state + 1
                b == '\n'.code && state == 0 -> 4
                else -> 0
            }
            if (state == 4) break
        }
        val text = String(headerBytes.toByteArray(), StandardCharsets.ISO_8859_1)
        val lineEnd = text.indexOf('\n')
        return (if (lineEnd >= 0) text.substring(0, lineEnd) else text).trim()
    }

    private fun readFully(inp: InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = inp.read(buf, off, buf.size - off)
            if (n < 0) throw EOFException("Unexpected EOF")
            off += n
        }
    }

    override fun close() {
        closed = true
        try { server.close() } catch (_: Exception) {}
        pool.shutdownNow()
    }
}
