package com.qiaoyujoe.vpnhelper

import java.nio.charset.StandardCharsets

/**
 * Peeks the first TCP payload bytes to recover the real hostname from:
 * 1) TLS ClientHello SNI extension (0x0000)
 * 2) Plaintext HTTP Host header
 */
object TlsSniffer {
    data class SniffResult(val host: String?, val kind: String)

    private val HTTP_METHODS = listOf(
        "GET ", "POST ", "PUT ", "DELETE ", "HEAD ", "OPTIONS ", "PATCH ", "CONNECT "
    )

    fun sniff(data: ByteArray, length: Int): SniffResult {
        if (length <= 0) return SniffResult(null, "TCP")
        // Check TLS Handshake record: contentType = 0x16, version 0x03 0x00..0x04
        if (length >= 5 && (data[0].toInt() and 0xFF) == 0x16 && (data[1].toInt() and 0xFF) == 0x03) {
            val sni = parseTlsSni(data, length)
            return SniffResult(sni, if (sni != null) "SNI" else "TLS")
        }
        val httpHost = parseHttpHost(data, length)
        if (httpHost != null) {
            return SniffResult(httpHost, "HTTP")
        }
        return SniffResult(null, "TCP")
    }

    private fun parseTlsSni(buf: ByteArray, len: Int): String? {
        if (len < 43) return null
        val recordLen = ((buf[3].toInt() and 0xFF) shl 8) or (buf[4].toInt() and 0xFF)
        var pos = 5
        val recordEnd = minOf(len, 5 + recordLen)
        if (pos + 4 > recordEnd) return null
        if ((buf[pos].toInt() and 0xFF) != 0x01) return null // ClientHello
        pos += 4 // handshake header (type + 3-byte length)
        pos += 2 + 32 // client_version + random
        if (pos >= recordEnd) return null

        val sessionIdLen = buf[pos].toInt() and 0xFF
        pos += 1 + sessionIdLen
        if (pos + 2 > recordEnd) return null

        val cipherSuitesLen = ((buf[pos].toInt() and 0xFF) shl 8) or (buf[pos + 1].toInt() and 0xFF)
        pos += 2 + cipherSuitesLen
        if (pos + 1 > recordEnd) return null

        val compMethodsLen = buf[pos].toInt() and 0xFF
        pos += 1 + compMethodsLen
        if (pos + 2 > recordEnd) return null

        val extTotalLen = ((buf[pos].toInt() and 0xFF) shl 8) or (buf[pos + 1].toInt() and 0xFF)
        pos += 2
        val extEnd = minOf(recordEnd, pos + extTotalLen)

        while (pos + 4 <= extEnd) {
            val extType = ((buf[pos].toInt() and 0xFF) shl 8) or (buf[pos + 1].toInt() and 0xFF)
            val extLen = ((buf[pos + 2].toInt() and 0xFF) shl 8) or (buf[pos + 3].toInt() and 0xFF)
            pos += 4
            if (pos + extLen > extEnd) break
            if (extType == 0x0000 && extLen >= 5) {
                var sPos = pos + 2 // skip server_name_list_length
                val sEnd = pos + extLen
                while (sPos + 3 <= sEnd) {
                    val nameType = buf[sPos].toInt() and 0xFF
                    val nameLen = ((buf[sPos + 1].toInt() and 0xFF) shl 8) or (buf[sPos + 2].toInt() and 0xFF)
                    sPos += 3
                    if (sPos + nameLen > sEnd) break
                    if (nameType == 0x00 && nameLen > 0) {
                        val name = String(buf, sPos, nameLen, StandardCharsets.US_ASCII).trim()
                        if (name.isNotEmpty()) return name
                    }
                    sPos += nameLen
                }
            }
            pos += extLen
        }
        return null
    }

    private fun parseHttpHost(buf: ByteArray, len: Int): String? {
        val sample = String(buf, 0, minOf(len, 2048), StandardCharsets.ISO_8859_1)
        if (HTTP_METHODS.none { sample.startsWith(it) }) return null
        val lines = sample.split("\r\n", "\n")
        for (i in 1 until lines.size) {
            val line = lines[i]
            if (line.isEmpty()) break
            if (line.startsWith("Host:", ignoreCase = true)) {
                val rawHost = line.substring(5).trim()
                if (rawHost.isEmpty()) return null
                // Strip optional :port for CONNECT target formatting
                val colon = rawHost.lastIndexOf(':')
                return if (colon > 0 && !rawHost.startsWith("[")) {
                    rawHost.substring(0, colon)
                } else {
                    rawHost
                }
            }
        }
        return null
    }
}
