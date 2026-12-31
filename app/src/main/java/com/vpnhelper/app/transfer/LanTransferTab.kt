package com.vpnhelper.app.transfer

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import com.vpnhelper.app.R
import com.vpnhelper.app.UiTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class LanTransferTab(
    private val activity: AppCompatActivity,
    private val onPickFilesForShare: () -> Unit,
    private val onPickFilesForPeer: (PeerDevice) -> Unit,
    private val onPickFilesForSystemShare: () -> Unit,
    private val onRequestWifiDirectPerms: (() -> Unit) -> Unit,
    private val onRequestCameraPerm: (() -> Unit) -> Unit,
    private val onRequestBlePermsSoft: () -> Unit = {},
    private val onRequestWifiLocationPerm: () -> Unit = {}
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main + kotlinx.coroutines.CoroutineExceptionHandler { _, e ->
        android.util.Log.e("LanPerf", "LanTransferTab coroutine error", e)
    })
    val wifiDirectManager = WifiDirectManager(activity)
    private var wifiDirectRegistered = false
    private var cachedQrUrl: String? = null
    private var cachedQrBmp: android.graphics.Bitmap? = null
    private val fetchingPeerIds = ConcurrentHashMap.newKeySet<String>()
    private val invitingPeerIds = ConcurrentHashMap.newKeySet<String>()
    private var showingConnectReq: IncomingConnectRequest? = null
    private var connectDialog: Dialog? = null
    private var qrDialog: Dialog? = null
    private var qrOpenPeerCount: Int = 0
    private var qrOpenWsCount: Int = 0

    // V9 Scheme A 3-tab state: 0 = 接收, 1 = 我共享, 2 = 文本
    private var subTab: Int = 0

    private fun getOrCreateQr(url: String, sizePx: Int): android.graphics.Bitmap {
        if (cachedQrUrl == url && cachedQrBmp != null) return cachedQrBmp!!
        val bmp = NetworkUtils.generateQrBitmap(url, sizePx)
        cachedQrUrl = url
        cachedQrBmp = bmp
        return bmp
    }

    fun ensureWifiDirectRegistered() {
        if (!wifiDirectRegistered) {
            wifiDirectManager.register()
            wifiDirectRegistered = true
        }
    }

    fun release() {
        if (wifiDirectRegistered) {
            wifiDirectManager.unregister()
            wifiDirectRegistered = false
        }
    }

    fun render(t: UiTheme, container: LinearLayout) {
        ensureWifiDirectRegistered()
        checkPendingConnectDialog()
        renderTopBar(t, container)
        renderHeroSection(t, container)
        renderBatteryBannerIfNeeded(t, container)
        renderPeersRailSection(t, container)
        renderUnderlineTabs(t, container)
        when (subTab) {
            1 -> renderSharedStream(t, container)
            2 -> renderTextStream(t, container)
            else -> renderReceivedStream(t, container)
        }
    }

    // -------------------------------------------------------------------------
    // 1. V9 Top Bar: "局域网快传" + 二维码 / 连接 pills
    // -------------------------------------------------------------------------
    private fun renderTopBar(t: UiTheme, container: LinearLayout) {
        val running = TransferState.serverRunning
        val url = TransferState.activeUrl()

        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(t.dp(16), t.dp(10), t.dp(16), t.dp(6))
        }
        bar.addView(TextView(activity).apply {
            text = "局域网快传"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.ink1)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = t.dp(8) })

        val acts = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        if (running && url != null) {
            val qrPill = makeIconPill(t, R.drawable.ic_qr, "二维码") {
                showLargeQrDialog(t, url)
            }
            acts.addView(qrPill, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = t.dp(6) })
        }

        val scanPill = makeIconPill(t, R.drawable.ic_scan, "扫码") {
            showManualConnectDialog(t)
        }
        acts.addView(scanPill, LinearLayout.LayoutParams(-2, -2))

        bar.addView(acts)
        container.addView(bar, LinearLayout.LayoutParams(-1, -2))
    }

    private fun makeIconPill(t: UiTheme, iconRes: Int, label: String, onClick: () -> Unit): LinearLayout {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = t.rippleBox(t.surface, 99, t.lineStrong, 1)
            minimumHeight = t.dp(30)
            setPadding(t.dp(10), t.dp(5), t.dp(10), t.dp(5))
            setOnClickListener { onClick() }
            addView(ImageView(activity).apply {
                setImageResource(iconRes)
                imageTintList = ColorStateList.valueOf(t.ink2)
            }, LinearLayout.LayoutParams(t.dp(14), t.dp(14)).apply { marginEnd = t.dp(5) })
            addView(TextView(activity).apply {
                text = label
                textSize = 11.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(t.ink2)
                maxLines = 1
            })
        }.also { t.attachPressFeedback(it, 0.95f) }
    }

    // -------------------------------------------------------------------------
    // 2. V9 Scheme A Frameless Hero (128dp)
    // -------------------------------------------------------------------------
    private fun renderHeroSection(t: UiTheme, container: LinearLayout) {
        val running = TransferState.serverRunning
        val hero = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(t.dp(16), t.dp(10), t.dp(16), t.dp(12))
            minimumHeight = t.dp(128)
        }

        if (running) {
            // Core Row: symmetric 3-part row (left weight=1 spacer | centered 52dp power core | right weight=1 PIN block)
            // Guarantees power core stays dead-center while PIN never overlaps or clips off-screen on any DPI/font scale.
            val coreRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                clipChildren = false
                clipToPadding = false
            }

            // Left column (weight=1): current Wi-Fi status, symmetrically balancing right-side PIN block
            val wifiHang = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setPadding(0, 0, t.dp(14), 0)
            }
            wifiHang.addView(buildWifiStatusBlock(t), LinearLayout.LayoutParams(-2, -2))
            coreRow.addView(wifiHang, LinearLayout.LayoutParams(0, -2, 1f))

            val pwrBorder = Color.argb(92, Color.red(t.green), Color.green(t.green), Color.blue(t.green))
            val pwrCore = FrameLayout(activity).apply {
                background = t.rippleBox(t.greenBg, 18, pwrBorder, 2)
                contentDescription = "关闭局域网快传"
                setOnClickListener {
                    LanTransferClient.cancelAllTransfers()
                    val peersSnapshot = TransferState.peers.values.toList()
                    scope.launch {
                        peersSnapshot.forEach { LanTransferClient.unregisterSelfFromPeer(it) }
                    }
                    wifiDirectManager.disconnect()
                    LanTransferService.stop(activity)
                }
            }
            t.attachPressFeedback(pwrCore, 0.93f, haptic = true)
            pwrCore.addView(ImageView(activity).apply {
                setImageResource(R.drawable.ic_power)
                imageTintList = ColorStateList.valueOf(t.greenInk)
            }, FrameLayout.LayoutParams(t.dp(22), t.dp(22), Gravity.CENTER))
            coreRow.addView(pwrCore, LinearLayout.LayoutParams(t.dp(52), t.dp(52)))

            // Right-aligned PIN switch & 4-digit code badge (contained strictly inside right weight=1 column)
            val pinHang = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                setPadding(t.dp(8), 0, 0, 0)
            }
            val pinOn = TransferState.pinEnabled
            val pinTop = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(t.dp(6), t.dp(4), 0, t.dp(4))
                setOnClickListener {
                    val next = !TransferState.pinEnabled
                    TransferState.pinEnabled = next
                    if (next && TransferState.pinCode.isEmpty()) {
                        TransferState.generateRandomPin()
                    }
                    TransferState.notifyChanged()
                }
            }
            pinTop.addView(TextView(activity).apply {
                text = "PIN"
                textSize = 11.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(if (pinOn) t.greenInk else t.ink3)
                maxLines = 1
            }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = t.dp(6) })

            val pillTrack = FrameLayout(activity).apply {
                background = t.box(if (pinOn) t.green else t.lineStrong, 99)
                setPadding(t.dp(2), t.dp(2), t.dp(2), t.dp(2))
            }
            val pillThumb = View(activity).apply {
                background = t.oval(Color.WHITE)
                elevation = t.dp(1).toFloat()
            }
            pillTrack.addView(
                pillThumb,
                FrameLayout.LayoutParams(t.dp(16), t.dp(16), if (pinOn) Gravity.END or Gravity.CENTER_VERTICAL else Gravity.START or Gravity.CENTER_VERTICAL)
            )
            pinTop.addView(pillTrack, LinearLayout.LayoutParams(t.dp(36), t.dp(20)))
            pinHang.addView(pinTop, LinearLayout.LayoutParams(-2, -2))

            val pinBadge = TextView(activity).apply {
                text = TransferState.pinCode.ifEmpty { "----" }
                textSize = 11f
                typeface = Typeface.MONOSPACE
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                letterSpacing = 0.14f
                setTextColor(t.greenInk)
                background = t.box(t.greenBg, 6)
                setPadding(t.dp(7), t.dp(2), t.dp(7), t.dp(2))
                visibility = if (pinOn) View.VISIBLE else View.INVISIBLE
                maxLines = 1
                setOnClickListener {
                    if (TransferState.pinEnabled) {
                        copyToClipboard(TransferState.pinCode, "已复制 PIN 码")
                    }
                }
            }
            pinHang.addView(pinBadge, LinearLayout.LayoutParams(-2, -2).apply { topMargin = t.dp(3) })
            coreRow.addView(pinHang, LinearLayout.LayoutParams(0, -2, 1f))

            hero.addView(coreRow, LinearLayout.LayoutParams(-1, -2))

            // Responsive IP:Port (never wraps or overflows on narrow screens / large font scales)
            val ip = TransferState.selectedIp ?: TransferState.localIps.firstOrNull()
            val port = TransferState.serverPort
            if (ip != null) {
                val url = "http://$ip:$port"
                val span = SpannableStringBuilder("$ip:$port").apply {
                    setSpan(ForegroundColorSpan(t.greenInk), ip.length, ip.length + 1 + port.toString().length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                val addrTv = TextView(activity).apply {
                    text = span
                    textSize = 20f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    fontFeatureSettings = "tnum"
                    letterSpacing = -0.02f
                    setTextColor(t.ink1)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    gravity = Gravity.CENTER
                    background = t.rippleTransparent(12)
                    setPadding(t.dp(12), t.dp(6), t.dp(12), t.dp(4))
                    setOnClickListener { copyToClipboard(url, "已复制 $url") }
                }
                t.attachPressFeedback(addrTv, 0.98f)
                hero.addView(addrTv, LinearLayout.LayoutParams(-1, -2).apply { topMargin = t.dp(6) })
            } else {
                hero.addView(TextView(activity).apply {
                    text = "未检测到局域网 IP · 请连接 Wi-Fi 或开启热点"
                    textSize = 12f
                    setTextColor(t.amber)
                    gravity = Gravity.CENTER
                    setPadding(t.dp(8), t.dp(10), t.dp(8), t.dp(4))
                    setOnClickListener {
                        val ips = NetworkUtils.getLanIpv4Addresses().map { it.ip }
                        TransferState.localIps = ips
                        TransferState.selectedIp = ips.firstOrNull()
                        val (wl, nl) = NetworkUtils.resolveCurrentWifiLabel(activity)
                        TransferState.currentWifiLabel = wl
                        TransferState.wifiNeedsLocationPerm = nl
                        TransferState.notifyChanged()
                    }
                })
            }
        } else {
            // OFF state: dashed green-tinted full-bleed zone with 52dp green power core
            val offZone = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                val fill = Color.argb(15, Color.red(t.green), Color.green(t.green), Color.blue(t.green))
                val dashStroke = Color.argb(96, Color.red(t.green), Color.green(t.green), Color.blue(t.green))
                background = GradientDrawable().apply {
                    setColor(fill)
                    cornerRadius = t.dp(18).toFloat()
                    setStroke(t.dp(1), dashStroke, t.dp(6).toFloat(), t.dp(4).toFloat())
                }
                setPadding(t.dp(16), t.dp(18), t.dp(16), t.dp(18))
                setOnClickListener {
                    onRequestBlePermsSoft()
                    LanTransferService.start(activity)
                }
            }
            t.attachPressFeedback(offZone, 0.985f, haptic = true)

            val offCore = FrameLayout(activity).apply {
                background = t.box(t.green, 18)
                elevation = t.dp(4).toFloat()
            }
            offCore.addView(ImageView(activity).apply {
                setImageResource(R.drawable.ic_power)
                imageTintList = ColorStateList.valueOf(t.onAccent)
            }, FrameLayout.LayoutParams(t.dp(22), t.dp(22), Gravity.CENTER))
            // V9 v9IdleBreathe subtle pulse
            ObjectAnimator.ofPropertyValuesHolder(
                offCore,
                PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.045f),
                PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.045f)
            ).apply {
                duration = 1250L
                repeatMode = ValueAnimator.REVERSE
                repeatCount = ValueAnimator.INFINITE
                start()
            }
            offZone.addView(offCore, LinearLayout.LayoutParams(t.dp(52), t.dp(52)))

            offZone.addView(TextView(activity).apply {
                text = "开启快传"
                textSize = 14.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(t.ink1)
            }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = t.dp(10) })

            offZone.minimumHeight = t.dp(120)
            hero.addView(offZone, LinearLayout.LayoutParams(-1, -2))
        }

        container.addView(hero, LinearLayout.LayoutParams(-1, -2))
    }

    private fun buildWifiStatusBlock(t: UiTheme): View {
        if (TransferState.currentWifiLabel.isEmpty()) {
            val (wl, nl) = NetworkUtils.resolveCurrentWifiLabel(activity)
            TransferState.currentWifiLabel = wl
            TransferState.wifiNeedsLocationPerm = nl
        }
        val raw = TransferState.currentWifiLabel
        val needsLoc = TransferState.wifiNeedsLocationPerm
        val isOffline = raw.startsWith("未连接")
        val dotColor = if (isOffline) t.amber else t.green
        val (titleText, subText) = if (raw.startsWith("Wi-Fi · ")) {
            "Wi-Fi" to raw.removePrefix("Wi-Fi · ")
        } else {
            (if (isOffline) "网络" else "Wi-Fi") to raw
        }

        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            background = t.rippleTransparent(10)
            setPadding(t.dp(4), t.dp(4), t.dp(4), t.dp(4))
            setOnClickListener {
                try {
                    val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        Intent(Settings.Panel.ACTION_WIFI)
                    } else {
                        Intent(Settings.ACTION_WIFI_SETTINGS)
                    }
                    activity.startActivity(intent)
                } catch (_: Exception) {
                    try {
                        activity.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
                    } catch (_: Exception) {
                        toast("无法打开系统 Wi-Fi 设置")
                    }
                }
            }
            val top = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            top.addView(View(activity).apply {
                background = t.oval(dotColor)
            }, LinearLayout.LayoutParams(t.dp(6), t.dp(6)).apply { marginEnd = t.dp(5) })
            top.addView(TextView(activity).apply {
                text = titleText
                textSize = 11.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(if (isOffline) t.amber else t.greenInk)
                maxLines = 1
            })
            addView(top, LinearLayout.LayoutParams(-2, -2))
            addView(TextView(activity).apply {
                text = subText
                textSize = 11.5f
                setTextColor(if (isOffline) t.amber else t.ink2)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                maxWidth = t.dp(108)
            }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = t.dp(3) })
        }
    }

    private fun renderBatteryBannerIfNeeded(t: UiTheme, container: LinearLayout) {
        if (!TransferState.serverRunning) return
        val pm = activity.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        if (pm.isIgnoringBatteryOptimizations(activity.packageName)) return

        val batRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = t.rippleBox(t.amberBg, 10)
            setPadding(t.dp(12), t.dp(7), t.dp(12), t.dp(7))
            setOnClickListener {
                try {
                    val intent = Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:${activity.packageName}")
                    )
                    activity.startActivity(intent)
                } catch (_: Exception) {
                    try {
                        activity.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    } catch (_: Exception) {
                    }
                }
            }
        }
        batRow.addView(TextView(activity).apply {
            text = "建议关闭电池优化（防止息屏断传）"
            textSize = 11f
            setTextColor(t.amber)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        batRow.addView(TextView(activity).apply {
            text = "去设置"
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.amber)
        })
        container.addView(batRow, LinearLayout.LayoutParams(-1, -2).apply {
            leftMargin = t.dp(16)
            rightMargin = t.dp(16)
            bottomMargin = t.dp(10)
        })
    }

    // -------------------------------------------------------------------------
    // 3. V9 Scheme A AirDrop-Style Horizontal Device Rail
    // -------------------------------------------------------------------------
    private fun renderPeersRailSection(t: UiTheme, container: LinearLayout) {
        val running = TransferState.serverRunning
        // Top 1px hairline divider
        container.addView(View(activity).apply { setBackgroundColor(t.line) }, LinearLayout.LayoutParams(-1, 1))

        val sec = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, t.dp(12), 0, t.dp(12))
        }

        val head = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(t.dp(16), 0, t.dp(16), t.dp(10))
        }
        head.addView(TextView(activity).apply {
            text = "附近设备"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.ink3)
        }, LinearLayout.LayoutParams(0, -2, 1f))

        if (running) {
            if (TransferState.scanningPeers) {
                head.addView(TextView(activity).apply {
                    text = "扫描中…"
                    textSize = 11.5f
                    setTextColor(t.ink3)
                })
            } else {
                head.addView(TextView(activity).apply {
                    text = "刷新"
                    textSize = 11.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(t.greenInk)
                    background = t.rippleTransparent(8)
                    setPadding(t.dp(8), t.dp(2), t.dp(4), t.dp(2))
                    setOnClickListener {
                        onRequestBlePermsSoft()
                        LanTransferService.triggerScan(activity)
                    }
                })
            }
        }
        sec.addView(head)

        if (!running) {
            sec.addView(TextView(activity).apply {
                text = "开启快传后自动发现附近设备"
                textSize = 12f
                setTextColor(t.ink3)
                setPadding(t.dp(16), t.dp(2), t.dp(16), t.dp(4))
            })
            container.addView(sec, LinearLayout.LayoutParams(-1, -2))
            return
        }

        val selfIps = (TransferState.localIps + listOf("127.0.0.1")).toSet()
        val peers = TransferState.peers.values
            .filter { it.id != TransferState.deviceId && it.ip !in selfIps }
            .sortedByDescending { if (it.connected) Long.MAX_VALUE else it.lastSeenMs }

        if (peers.isEmpty()) {
            sec.addView(TextView(activity).apply {
                text = if (TransferState.scanningPeers) "正在扫描附近设备…" else "暂未发现附近设备，可点右上角「刷新」或「连接」"
                textSize = 12f
                setTextColor(t.ink3)
                setPadding(t.dp(16), t.dp(2), t.dp(16), t.dp(4))
            })
        } else {
            val hsv = HorizontalScrollView(activity).apply {
                isHorizontalScrollBarEnabled = false
                clipToPadding = false
                setPadding(t.dp(16), 0, t.dp(16), 0)
            }
            val rail = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
            }

            peers.forEach { peer ->
                val needsPin = peer.connected && peer.pinRequired && peer.pin.isEmpty()
                if (peer.connected && !needsPin) {
                    LanTransferClient.ensurePeerWs(peer)
                    if (TransferState.stalePeerFiles.remove(peer.id)) {
                        fetchRemoteFilesForPeer(peer, force = true)
                    } else if (!TransferState.remoteFilesByPeer.containsKey(peer.id)) {
                        fetchRemoteFilesForPeer(peer, force = false)
                    }
                }

                val isConn = peer.connected
                val isInv = !isConn && (peer.id in invitingPeerIds)

                val tile = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    setOnClickListener {
                        if (!isConn && !isInv) {
                            connectToPeer(peer)
                        } else if (needsPin) {
                            showPeerPinDialog(peer)
                        } else if (isConn) {
                            fetchRemoteFilesForPeer(peer, force = true)
                        }
                    }
                }
                t.attachPressFeedback(tile, 0.94f)

                val avatarWrap = FrameLayout(activity)
                val avatarBox = FrameLayout(activity).apply {
                    background = when {
                        isConn -> t.box(t.greenBg, 16, t.green, 2)
                        isInv -> t.box(t.amberBg, 16, t.amber, 2)
                        else -> t.box(t.surface, 16, t.lineStrong, 2)
                    }
                }
                avatarBox.addView(ImageView(activity).apply {
                    setImageResource(R.drawable.ic_phone)
                    imageTintList = ColorStateList.valueOf(
                        when {
                            isConn -> t.greenInk
                            isInv -> t.amber
                            else -> t.ink2
                        }
                    )
                }, FrameLayout.LayoutParams(t.dp(20), t.dp(20), Gravity.CENTER))
                avatarWrap.addView(avatarBox, FrameLayout.LayoutParams(t.dp(48), t.dp(48), Gravity.CENTER))

                if (isConn || isInv) {
                    val xBtn = FrameLayout(activity).apply {
                        background = t.oval(t.card, t.bg, 2)
                        contentDescription = if (isInv) "取消邀请" else "断开连接"
                        setOnClickListener {
                            if (isInv) {
                                invitingPeerIds.remove(peer.id)
                                TransferState.notifyChanged()
                            } else {
                                LanTransferService.onPeerDisconnected(peer.id, peer.name)
                                LanTransferClient.closePeerWs(peer.id)
                                scope.launch {
                                    LanTransferClient.unregisterSelfFromPeer(peer)
                                }
                                TransferState.peers[peer.id] = peer.copy(connected = false)
                                TransferState.remoteFilesByPeer.remove(peer.id)
                                TransferState.notifyChanged()
                            }
                        }
                    }
                    xBtn.addView(ImageView(activity).apply {
                        setImageResource(R.drawable.ic_close)
                        imageTintList = ColorStateList.valueOf(t.ink2)
                    }, FrameLayout.LayoutParams(t.dp(10), t.dp(10), Gravity.CENTER))
                    avatarWrap.addView(xBtn, FrameLayout.LayoutParams(t.dp(20), t.dp(20), Gravity.TOP or Gravity.END))
                }

                tile.addView(avatarWrap, LinearLayout.LayoutParams(t.dp(56), t.dp(54)))

                tile.addView(TextView(activity).apply {
                    text = peer.name
                    textSize = 11.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(t.ink1)
                    isSingleLine = true
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    gravity = Gravity.CENTER
                }, LinearLayout.LayoutParams(t.dp(74), -2).apply { topMargin = t.dp(2) })

                tile.addView(TextView(activity).apply {
                    text = when {
                        needsPin -> "需 PIN"
                        isConn -> "已连接"
                        isInv -> "邀请中…"
                        else -> "点击连接"
                    }
                    textSize = 10f
                    if (isConn || isInv) setTypeface(null, Typeface.BOLD)
                    setTextColor(
                        when {
                            isConn -> t.greenInk
                            isInv || needsPin -> t.amber
                            else -> t.ink3
                        }
                    )
                    gravity = Gravity.CENTER
                }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = t.dp(1) })

                rail.addView(tile, LinearLayout.LayoutParams(t.dp(76), -2).apply { marginEnd = t.dp(8) })
            }

            hsv.addView(rail)
            sec.addView(hsv, LinearLayout.LayoutParams(-1, -2))
        }

        container.addView(sec, LinearLayout.LayoutParams(-1, -2))
    }

    // -------------------------------------------------------------------------
    // 4. V9 Full-Bleed 3-Tab Underline Bar (接收 | 我共享 | 文本)
    // -------------------------------------------------------------------------
    private fun renderUnderlineTabs(t: UiTheme, container: LinearLayout) {
        container.addView(View(activity).apply { setBackgroundColor(t.line) }, LinearLayout.LayoutParams(-1, 1))

        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(t.bg)
        }
        TransferState.activeTransferSubTab = subTab
        if (subTab == 0) TransferState.unreadReceivedCount = 0
        if (subTab == 2) TransferState.unreadTextCount = 0
        val hasIncomingActive = TransferState.activeTransfers.values.any { !it.finished && !it.isUpload }
        val hasOutgoingActive = TransferState.activeTransfers.values.any { !it.finished && it.isUpload }
        val labels = arrayOf("接收", "我共享", "文本")
        labels.forEachIndexed { idx, label ->
            val active = subTab == idx
            val showDot = (idx == 0 && hasIncomingActive) || (idx == 1 && hasOutgoingActive)
            val unread = when (idx) {
                0 -> if (!active) TransferState.unreadReceivedCount else 0
                2 -> if (!active) TransferState.unreadTextCount else 0
                else -> 0
            }
            val col = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                background = t.rippleTransparent(0)
                setOnClickListener {
                    if (subTab != idx) {
                        subTab = idx
                        TransferState.activeTransferSubTab = idx
                        if (idx == 0) TransferState.unreadReceivedCount = 0
                        if (idx == 2) TransferState.unreadTextCount = 0
                        TransferState.notifyChanged()
                    }
                }
            }
            val labelBox = FrameLayout(activity)
            labelBox.addView(TextView(activity).apply {
                text = label
                textSize = 12.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(if (active) t.ink1 else t.ink3)
                maxLines = 1
                gravity = Gravity.CENTER
                setPadding(0, t.dp(10), 0, t.dp(8))
            }, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
            if (unread > 0) {
                labelBox.addView(TextView(activity).apply {
                    text = if (unread > 99) "99+" else unread.toString()
                    textSize = 9f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    background = t.box(t.red, 99)
                    setPadding(t.dp(5), t.dp(1), t.dp(5), t.dp(1))
                    minWidth = t.dp(15)
                }, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply {
                    topMargin = t.dp(4)
                    rightMargin = t.dp(10)
                })
            } else if (showDot) {
                labelBox.addView(View(activity).apply {
                    background = t.oval(t.green)
                }, FrameLayout.LayoutParams(t.dp(6), t.dp(6), Gravity.TOP or Gravity.END).apply {
                    topMargin = t.dp(8)
                    rightMargin = t.dp(16)
                })
            }
            col.addView(labelBox, LinearLayout.LayoutParams(-1, -2))

            val underline = View(activity).apply {
                background = if (active) t.box(t.green, 99) else null
            }
            col.addView(underline, LinearLayout.LayoutParams(t.dp(40), t.dp(2)))
            bar.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
        }
        container.addView(bar, LinearLayout.LayoutParams(-1, -2))
        container.addView(View(activity).apply { setBackgroundColor(t.line) }, LinearLayout.LayoutParams(-1, 1))
    }

    // -------------------------------------------------------------------------
    // 5A. Tab 0: 接收 (Remote peer files + active incoming + received files)
    // -------------------------------------------------------------------------
    private fun renderReceivedStream(t: UiTheme, container: LinearLayout) {
        val activeIncoming = TransferState.activeTransfers.values.filter { (!it.finished || it.error != null) && !it.isUpload }
        val connectedPeers = TransferState.peers.values.filter { it.connected }
        val activePeerIds = connectedPeers.map { it.id }.toSet()
        TransferState.remoteFilesByPeer.keys.retainAll(activePeerIds)

        val receivedLocal = TransferState.sharedFiles.filter { it.isReceived }
        val receivedKeys = receivedLocal.map { "${it.name}|${it.size}" }.toSet()
        val receivedIds = receivedLocal.map { it.id }.toSet()
        val remoteFiles = connectedPeers.flatMap { peer ->
            (TransferState.remoteFilesByPeer[peer.id] ?: emptyList())
                .filter { rf -> !rf.isReceived && rf.id !in receivedIds && "${rf.name}|${rf.size}" !in receivedKeys }
                .map { peer to it }
        }

        // Match incoming progress onto remoteFiles or receivedLocal so we never duplicate rows
        val matchedIds = mutableSetOf<String>()
        val remoteProgMap = HashMap<String, TransferProgress>()
        remoteFiles.forEach { (_, rf) ->
            val p = activeIncoming.firstOrNull {
                it.id !in matchedIds && (it.id == "dl_${rf.id}" || it.fileName == rf.name)
            }
            if (p != null) {
                matchedIds.add(p.id)
                remoteProgMap[rf.id] = p
            }
        }
        val unmatchedIncoming = activeIncoming.filter { it.id !in matchedIds }

        val totalCount = receivedLocal.size + remoteFiles.size + unmatchedIncoming.size

        // Stream head
        val head = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(t.dp(16), t.dp(11), t.dp(16), t.dp(8))
        }
        head.addView(TextView(activity).apply {
            text = if (totalCount > 0) "接收列表 ($totalCount)" else "接收列表"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.ink3)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        if (receivedLocal.isNotEmpty()) {
            head.addView(TextView(activity).apply {
                text = "清空"
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                setTextColor(t.redInk)
                background = t.rippleBox(t.well, 99, t.line, 1)
                setPadding(t.dp(10), t.dp(4), t.dp(10), t.dp(4))
                setOnClickListener {
                    TransferState.sharedFiles.removeAll { it.isReceived }
                    LanTransferService.broadcastFiles(activity)
                    TransferState.notifyChanged()
                }
            })
        }
        container.addView(head, LinearLayout.LayoutParams(-1, -2))

        if (totalCount == 0) {
            container.addView(TextView(activity).apply {
                text = "暂未收到其他设备发来的文件"
                textSize = 12f
                setTextColor(t.ink3)
                gravity = Gravity.CENTER
                setPadding(t.dp(16), t.dp(28), t.dp(16), t.dp(28))
            }, LinearLayout.LayoutParams(-1, -2))
            return
        }

        // 1) Active incoming pushed files (not yet saved to Downloads)
        unmatchedIncoming.forEach { prog ->
            addStreamFileRow(
                t = t,
                container = container,
                fileName = prog.fileName,
                subtitle = formatProgSubtitle(prog),
                subtitleColor = if (prog.error != null) t.redInk else t.greenInk,
                progress = prog,
                onRowClick = null,
                actionView = buildProgAction(t, prog)
            )
        }

        // 2) Remote peer shared files waiting for manual download (tap row or 接收 pill)
        remoteFiles.forEach { (peer, rf) ->
            val prog = remoteProgMap[rf.id]
            val startDownload: () -> Unit = {
                scope.launch {
                    val res = LanTransferClient.downloadFileFromPeer(activity, peer, rf)
                    if (res.isSuccess) {
                        TransferState.remoteFilesByPeer[peer.id] =
                            (TransferState.remoteFilesByPeer[peer.id] ?: emptyList()).filter { it.id != rf.id }
                        TransferState.notifyChanged()
                        toast("已保存到 Download/VPNHelper/${rf.name}")
                    } else {
                        toast("接收失败：${res.exceptionOrNull()?.message}")
                    }
                }
            }
            val actView: View? = if (prog != null) buildProgAction(t, prog) else null
            addStreamFileRow(
                t = t,
                container = container,
                fileName = rf.name,
                subtitle = if (prog != null) formatProgSubtitle(prog) else "${NetworkUtils.formatBytes(rf.size)} · 来自 ${peer.name} · 点击接收",
                subtitleColor = when {
                    prog?.error != null -> t.redInk
                    prog != null -> t.greenInk
                    else -> t.blue
                },
                progress = prog,
                onRowClick = if (prog == null) startDownload else null,
                actionView = actView
            )
        }

        // 3) Already received files
        receivedLocal.forEach { file ->
            val acts = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            acts.addView(TextView(activity).apply {
                text = "分享"
                textSize = 11.5f
                setTextColor(t.blue)
                background = t.rippleTransparent(8)
                setPadding(t.dp(8), t.dp(6), t.dp(6), t.dp(6))
                setOnClickListener { NetworkUtils.shareViaSystem(activity, listOf(file)) }
            })
            acts.addView(ImageView(activity).apply {
                setImageResource(R.drawable.ic_close)
                imageTintList = ColorStateList.valueOf(t.ink3)
                background = t.rippleTransparent(16)
                setPadding(t.dp(7), t.dp(7), t.dp(7), t.dp(7))
                contentDescription = "删除记录"
                setOnClickListener {
                    TransferState.removeSharedFile(file.id)
                    LanTransferService.broadcastFiles(activity)
                }
            }, LinearLayout.LayoutParams(t.dp(28), t.dp(28)))

            addStreamFileRow(
                t = t,
                container = container,
                fileName = file.name,
                subtitle = "${NetworkUtils.formatBytes(file.size)} · 来自 ${file.fromDevice}",
                subtitleColor = t.ink3,
                doneTagText = "✓ 已接收",
                progress = null,
                onRowClick = {
                    try {
                        NetworkUtils.openReceivedFile(activity, file)
                    } catch (e: Exception) {
                        toast("打开失败：${e.message}")
                    }
                },
                actionView = acts
            )
        }
    }

    // -------------------------------------------------------------------------
    // 5B. Tab 1: 我共享 (My shared files + outgoing active transfers)
    // -------------------------------------------------------------------------
    private fun renderSharedStream(t: UiTheme, container: LinearLayout) {
        val activeOutgoing = TransferState.activeTransfers.values.filter { (!it.finished || it.error != null) && it.isUpload }
        val sharedLocal = TransferState.sharedFiles.filter { !it.isReceived }

        val matchedIds = mutableSetOf<String>()
        val localProgsMap = HashMap<String, List<TransferProgress>>()
        sharedLocal.forEach { f ->
            val list = activeOutgoing.filter {
                it.id !in matchedIds && (it.id.startsWith("dl_${f.id}_") || it.fileName == f.name)
            }
            if (list.isNotEmpty()) {
                list.forEach { matchedIds.add(it.id) }
                localProgsMap[f.id] = list
            }
        }
        val unmatchedOutgoing = activeOutgoing.filter { it.id !in matchedIds }
        val totalCount = sharedLocal.size + unmatchedOutgoing.size

        // Stream head with "+ 选择文件" primary pill
        val head = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(t.dp(16), t.dp(11), t.dp(16), t.dp(8))
        }
        head.addView(TextView(activity).apply {
            text = if (totalCount > 0) "我共享的文件 ($totalCount)" else "我共享的文件"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.ink3)
        }, LinearLayout.LayoutParams(0, -2, 1f))

        val addBtn = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = t.rippleBox(t.greenBg, 99)
            setPadding(t.dp(10), t.dp(5), t.dp(11), t.dp(5))
            setOnClickListener {
                if (!TransferState.serverRunning) LanTransferService.start(activity)
                onPickFilesForShare()
            }
            addView(ImageView(activity).apply {
                setImageResource(R.drawable.ic_plus)
                imageTintList = ColorStateList.valueOf(t.greenInk)
            }, LinearLayout.LayoutParams(t.dp(12), t.dp(12)).apply { marginEnd = t.dp(4) })
            addView(TextView(activity).apply {
                text = "分享文件"
                textSize = 11.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(t.greenInk)
            })
        }
        t.attachPressFeedback(addBtn, 0.96f)
        head.addView(addBtn)
        container.addView(head, LinearLayout.LayoutParams(-1, -2))

        if (totalCount == 0) {
            container.addView(TextView(activity).apply {
                text = "暂未共享本机文件，点击上方「分享文件」添加\n已连设备将自动开始接收，网页端也可直接下载"
                textSize = 12f
                setTextColor(t.ink3)
                gravity = Gravity.CENTER
                setLineSpacing(t.dpf(3f), 1f)
                setPadding(t.dp(16), t.dp(28), t.dp(16), t.dp(28))
            }, LinearLayout.LayoutParams(-1, -2))
            return
        }

        unmatchedOutgoing.forEach { prog ->
            addStreamFileRow(
                t = t,
                container = container,
                fileName = prog.fileName,
                subtitle = formatProgSubtitle(prog),
                subtitleColor = if (prog.error != null) t.redInk else t.greenInk,
                progress = prog,
                onRowClick = null,
                actionView = buildProgAction(t, prog)
            )
        }

        sharedLocal.forEach { file ->
            val progs = localProgsMap[file.id].orEmpty()
            val singleProg = if (progs.size == 1) progs.first() else null
            val multiProgs = if (progs.size > 1) progs else emptyList()
            val actView: View? = when {
                singleProg != null -> buildProgAction(t, singleProg)
                multiProgs.isNotEmpty() -> null
                else -> LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(TextView(activity).apply {
                        text = "分享"
                        textSize = 11.5f
                        setTextColor(t.blue)
                        background = t.rippleTransparent(8)
                        setPadding(t.dp(8), t.dp(6), t.dp(6), t.dp(6))
                        setOnClickListener { NetworkUtils.shareViaSystem(activity, listOf(file)) }
                    })
                    addView(ImageView(activity).apply {
                        setImageResource(R.drawable.ic_close)
                        imageTintList = ColorStateList.valueOf(t.ink3)
                        background = t.rippleTransparent(16)
                        setPadding(t.dp(7), t.dp(7), t.dp(7), t.dp(7))
                        contentDescription = "移除共享"
                        setOnClickListener {
                            TransferState.removeSharedFile(file.id)
                            LanTransferService.broadcastFiles(activity)
                        }
                    }, LinearLayout.LayoutParams(t.dp(28), t.dp(28)))
                }
            }
            val subText = when {
                singleProg != null -> formatProgSubtitle(singleProg)
                multiProgs.isNotEmpty() -> "正在同时发送给 ${multiProgs.size} 台设备"
                else -> {
                    val dlTag = if (file.downloadCount > 0) " · 已下载 ${file.downloadCount} 次" else " · 供下载"
                    "${NetworkUtils.formatBytes(file.size)}$dlTag"
                }
            }
            val subColor = when {
                singleProg?.error != null -> t.redInk
                singleProg != null || multiProgs.isNotEmpty() -> t.greenInk
                file.downloadCount > 0 -> t.greenInk
                else -> t.ink3
            }
            addStreamFileRow(
                t = t,
                container = container,
                fileName = file.name,
                subtitle = subText,
                subtitleColor = subColor,
                progress = singleProg,
                extraProgresses = multiProgs,
                onRowClick = if (progs.isEmpty()) {
                    {
                        try {
                            NetworkUtils.openReceivedFile(activity, file)
                        } catch (e: Exception) {
                            toast("打开失败：${e.message}")
                        }
                    }
                } else null,
                actionView = actView
            )
        }
    }

    // -------------------------------------------------------------------------
    // 5C. Tab 2: 文本 (Live text / clipboard composer + edge-to-edge stream)
    // -------------------------------------------------------------------------
    private fun renderTextStream(t: UiTheme, container: LinearLayout) {
        val head = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(t.dp(16), t.dp(11), t.dp(16), t.dp(8))
        }
        head.addView(TextView(activity).apply {
            text = "实时文本与剪贴板"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.ink3)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(TextView(activity).apply {
            text = "点击条目复制"
            textSize = 11f
            setTextColor(t.ink3)
        })
        container.addView(head, LinearLayout.LayoutParams(-1, -2))

        // Compact composer (v8-composer)
        val composerWrap = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = t.box(t.well, 10, t.line, 1)
            setPadding(t.dp(12), t.dp(4), t.dp(4), t.dp(4))
        }
        val edit = EditText(activity).apply {
            hint = "输入文本或代理地址…"
            textSize = 12.5f
            setTextColor(t.ink1)
            setHintTextColor(t.ink3)
            background = null
            setPadding(0, t.dp(6), t.dp(6), t.dp(6))
            maxLines = 3
        }
        composerWrap.addView(edit, LinearLayout.LayoutParams(0, -2, 1f))

        val sendBtn = TextView(activity).apply {
            text = "发送"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.onAccent)
            background = t.rippleBox(t.green, 8)
            setPadding(t.dp(14), t.dp(7), t.dp(14), t.dp(7))
            setOnClickListener {
                val txt = edit.text.toString().trim()
                if (txt.isEmpty()) return@setOnClickListener
                edit.setText("")
                edit.clearFocus()
                val msg = TextMessageItem(
                    id = UUID.randomUUID().toString(),
                    sender = TransferState.deviceName,
                    text = txt,
                    isSelf = true
                )
                TransferState.addMessage(msg)
                if (TransferState.serverRunning) {
                    LanTransferService.broadcastText(activity, msg.id)
                }
                val peers = TransferState.peers.values.filter { it.connected }
                if (peers.isNotEmpty()) {
                    scope.launch {
                        peers.forEach { p -> LanTransferClient.sendTextToPeer(p, txt, msgId = msg.id) }
                    }
                }
            }
        }
        t.attachPressFeedback(sendBtn, 0.95f)
        composerWrap.addView(sendBtn)
        container.addView(composerWrap, LinearLayout.LayoutParams(-1, -2).apply {
            leftMargin = t.dp(16)
            rightMargin = t.dp(16)
            bottomMargin = t.dp(12)
        })

        if (TransferState.messages.isEmpty()) {
            container.addView(TextView(activity).apply {
                text = "暂无文本消息，支持与已连手机及网页端实时互传"
                textSize = 12f
                setTextColor(t.ink3)
                gravity = Gravity.CENTER
                setPadding(t.dp(16), t.dp(20), t.dp(16), t.dp(24))
            }, LinearLayout.LayoutParams(-1, -2))
            return
        }

        TransferState.messages.take(20).forEach { msg ->
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = t.rippleTransparent(0)
                setPadding(t.dp(16), t.dp(11), t.dp(16), t.dp(11))
                setOnClickListener { copyToClipboard(msg.text, "已复制到剪贴板") }
            }
            row.addView(TextView(activity).apply {
                text = msg.sender
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                setTextColor(t.ink3)
            })
            row.addView(TextView(activity).apply {
                text = msg.text
                textSize = 13f
                setTextColor(t.ink1)
                setLineSpacing(t.dpf(2f), 1f)
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = t.dp(3) })
            container.addView(row, LinearLayout.LayoutParams(-1, -2))
            container.addView(View(activity).apply { setBackgroundColor(t.line) }, LinearLayout.LayoutParams(-1, 1))
        }
    }

    // -------------------------------------------------------------------------
    // Shared V9 Edge-to-Edge Stream Row Builder
    // -------------------------------------------------------------------------
    private fun addStreamFileRow(
        t: UiTheme,
        container: LinearLayout,
        fileName: String,
        subtitle: String,
        subtitleColor: Int,
        progress: TransferProgress?,
        onRowClick: (() -> Unit)?,
        actionView: View?,
        doneTagText: String? = null,
        extraProgresses: List<TransferProgress> = emptyList()
    ) {
        val transferring = (progress != null && !progress.finished && progress.error == null) || extraProgresses.isNotEmpty()
        val outer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = if (transferring) t.box(t.greenTint, 0) else t.rippleTransparent(0)
            setPadding(t.dp(16), t.dp(12), t.dp(14), if (progress != null || extraProgresses.isNotEmpty()) t.dp(13) else t.dp(12))
            if (onRowClick != null) setOnClickListener { onRowClick() }
        }
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        // 34dp file extension badge (v8-ext)
        val (extLabel, extBg, extInk) = resolveExtBadge(t, fileName)
        row.addView(TextView(activity).apply {
            text = extLabel
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(extInk)
            gravity = Gravity.CENTER
            background = t.box(extBg, 9)
        }, LinearLayout.LayoutParams(t.dp(34), t.dp(34)).apply { marginEnd = t.dp(11) })

        // Middle column: filename + meta + optional inline progress bar
        val col = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        col.addView(TextView(activity).apply {
            text = fileName
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            isSingleLine = true
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
            setTextColor(t.ink1)
        }, LinearLayout.LayoutParams(-1, -2))
        val metaRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val hasTag = !doneTagText.isNullOrEmpty()
        metaRow.addView(TextView(activity).apply {
            text = subtitle
            textSize = 11f
            setTextColor(subtitleColor)
            isSingleLine = true
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }, if (hasTag) LinearLayout.LayoutParams(0, -2, 1f) else LinearLayout.LayoutParams(-1, -2))
        if (hasTag) {
            metaRow.addView(TextView(activity).apply {
                text = doneTagText
                textSize = 10f
                setTypeface(null, Typeface.BOLD)
                setTextColor(t.greenInk)
                background = t.box(t.greenBg, 99)
                setPadding(t.dp(6), t.dp(1), t.dp(6), t.dp(1))
                maxLines = 1
            }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = t.dp(6) })
        }
        col.addView(metaRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = t.dp(2) })

        if (progress != null) {
            val pct = if (progress.totalBytes > 0) ((progress.bytesDone * 100) / progress.totalBytes).toInt().coerceIn(0, 100) else 0
            col.addView(ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                this.progress = pct
                progressTintList = ColorStateList.valueOf(if (progress.error != null) t.red else t.green)
                progressBackgroundTintList = ColorStateList.valueOf(t.well)
            }, LinearLayout.LayoutParams(-1, t.dp(4)).apply { topMargin = t.dp(6) })
        }
        row.addView(col, LinearLayout.LayoutParams(0, -2, 1f).apply {
            if (actionView != null) marginEnd = t.dp(8)
        })
        if (actionView != null) {
            row.addView(actionView)
        }
        outer.addView(row, LinearLayout.LayoutParams(-1, -2))

        // Per-endpoint progress sub-rows when simultaneously sending to multiple devices (single-endpoint cancel!)
        extraProgresses.forEach { p ->
            val sub = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(t.dp(45), t.dp(8), 0, 0)
            }
            val subCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            subCol.addView(TextView(activity).apply {
                text = formatProgSubtitle(p)
                textSize = 11f
                setTextColor(if (p.error != null) t.redInk else t.greenInk)
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
            })
            val pct = if (p.totalBytes > 0) ((p.bytesDone * 100) / p.totalBytes).toInt().coerceIn(0, 100) else 0
            subCol.addView(ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                this.progress = pct
                progressTintList = ColorStateList.valueOf(if (p.error != null) t.red else t.green)
                progressBackgroundTintList = ColorStateList.valueOf(t.well)
            }, LinearLayout.LayoutParams(-1, t.dp(4)).apply { topMargin = t.dp(4) })
            sub.addView(subCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = t.dp(8) })
            sub.addView(buildProgAction(t, p))
            outer.addView(sub, LinearLayout.LayoutParams(-1, -2))
        }

        container.addView(outer, LinearLayout.LayoutParams(-1, -2))
        container.addView(View(activity).apply { setBackgroundColor(t.line) }, LinearLayout.LayoutParams(-1, 1))
    }

    private fun resolveExtBadge(t: UiTheme, fileName: String): Triple<String, Int, Int> {
        val ext = fileName.substringAfterLast('.', "").uppercase(Locale.ROOT)
        val label = if (ext.isEmpty()) "FILE" else ext.take(4)
        return when (ext) {
            "APK" -> Triple(label, t.greenBg, t.greenInk)
            "CER", "PEM", "CRT", "P12", "KEY" -> Triple(label, t.amberBg, t.amber)
            "ZIP", "RAR", "7Z", "TAR", "GZ", "HAR", "JSON", "LOG", "PDF", "MP4", "MOV" -> Triple(label, t.blueBg, t.blue)
            else -> Triple(label, t.card, t.ink2)
        }
    }

    private fun buildProgAction(t: UiTheme, prog: TransferProgress): TextView {
        return if (prog.error != null) {
            TextView(activity).apply {
                text = "关闭"
                textSize = 11f
                setTextColor(t.ink3)
                background = t.rippleTransparent(8)
                setPadding(t.dp(8), t.dp(4), t.dp(4), t.dp(4))
                setOnClickListener {
                    TransferState.activeTransfers.remove(prog.id)
                    TransferState.notifyChanged()
                }
            }
        } else {
            TextView(activity).apply {
                text = "取消"
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                setTextColor(t.redInk)
                background = t.rippleBox(t.redBg, 99)
                setPadding(t.dp(10), t.dp(4), t.dp(10), t.dp(4))
                setOnClickListener {
                    LanTransferService.cancelTransferLocalAndNotify(prog)
                }
            }
        }
    }

    private fun formatProgSubtitle(prog: TransferProgress): String {
        val targetPrefix = if (prog.targetLabel.isNotEmpty()) "→ ${prog.targetLabel} · " else ""
        if (prog.error != null) return "$targetPrefix${prog.error}"
        val pct = if (prog.totalBytes > 0) ((prog.bytesDone * 100) / prog.totalBytes).toInt().coerceIn(0, 100) else 0
        val eta = NetworkUtils.formatEta((prog.totalBytes - prog.bytesDone).coerceAtLeast(0L), prog.speedBytesPerSec)
        val etaSuffix = if (eta.isNotEmpty()) " · $eta" else ""
        val rttSuffix = if (prog.rttMs >= 0) " · ${prog.rttMs}ms" else ""
        return "$targetPrefix$pct% · ${NetworkUtils.formatBytes(prog.bytesDone)} / ${NetworkUtils.formatBytes(prog.totalBytes)} · ${NetworkUtils.formatSpeed(prog.speedBytesPerSec)}$etaSuffix$rttSuffix"
    }

    // -------------------------------------------------------------------------
    // V9 Bottom Sheets & Peer Actions
    // -------------------------------------------------------------------------
    private fun createV9Sheet(t: UiTheme, titleText: String, contentBuilder: (Dialog, LinearLayout) -> Unit): Dialog {
        val dialog = Dialog(activity, R.style.BottomSheetDialogTheme)
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(t.bg)
                val r = t.dp(22).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            setPadding(t.dp(16), t.dp(10), t.dp(16), t.dp(22))
        }
        // Drag handle
        val handle = View(activity).apply {
            background = t.box(t.ink3, 4)
            alpha = 0.28f
        }
        root.addView(handle, LinearLayout.LayoutParams(t.dp(36), t.dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = t.dp(12)
        })
        // Sheet header
        val head = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(t.dp(2), 0, t.dp(2), t.dp(14))
        }
        head.addView(TextView(activity).apply {
            text = titleText
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.ink1)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(head)

        contentBuilder(dialog, root)

        dialog.setContentView(root)
        dialog.setCanceledOnTouchOutside(true)
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            decorView.setPadding(0, 0, 0, 0)
            setGravity(Gravity.BOTTOM)
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        return dialog
    }

    private fun dismissQrDialogIfShowing() {
        val qd = qrDialog ?: return
        qrDialog = null
        try { if (qd.isShowing) qd.dismiss() } catch (_: Exception) {}
    }

    private fun showLargeQrDialog(t: UiTheme, url: String) {
        dismissQrDialogIfShowing()
        qrOpenPeerCount = TransferState.peers.values.count { it.connected }
        qrOpenWsCount = TransferState.connectedClientsCount
        val dialog = createV9Sheet(t, "扫码访问局域网快传") { dlg, body ->
            val stage = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                background = t.box(t.well, 16, t.line, 1)
                setPadding(t.dp(16), t.dp(18), t.dp(16), t.dp(18))
            }
            val bmp = getOrCreateQr(url, t.dp(188))
            stage.addView(ImageView(activity).apply {
                setImageBitmap(bmp)
                background = t.box(Color.WHITE, 12)
                setPadding(t.dp(10), t.dp(10), t.dp(10), t.dp(10))
            }, LinearLayout.LayoutParams(t.dp(188), t.dp(188)))
            stage.addView(TextView(activity).apply {
                text = url
                textSize = 15f
                typeface = Typeface.MONOSPACE
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                setTextColor(t.ink1)
                setPadding(0, t.dp(12), 0, t.dp(4))
            })
            stage.addView(TextView(activity).apply {
                text = "同一 Wi-Fi / 热点下使用浏览器或相机扫码即可互传"
                textSize = 12f
                setTextColor(t.ink3)
                gravity = Gravity.CENTER
            })
            if (TransferState.pinEnabled && TransferState.pinCode.isNotEmpty()) {
                val pinRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                pinRow.addView(TextView(activity).apply {
                    text = "访问 PIN 码"
                    textSize = 12f
                    setTextColor(t.ink2)
                }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = t.dp(6) })
                pinRow.addView(TextView(activity).apply {
                    text = TransferState.pinCode
                    textSize = 12f
                    typeface = Typeface.MONOSPACE
                    setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                    letterSpacing = 0.14f
                    setTextColor(t.greenInk)
                    background = t.box(t.greenBg, 6)
                    setPadding(t.dp(8), t.dp(2), t.dp(8), t.dp(2))
                })
                stage.addView(pinRow, LinearLayout.LayoutParams(-2, -2).apply { topMargin = t.dp(10) })
            }
            body.addView(stage, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = t.dp(12) })

            val copyBtn = TextView(activity).apply {
                text = "复制访问地址"
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(t.onAccent)
                gravity = Gravity.CENTER
                background = t.rippleBox(t.green, 12)
                setOnClickListener {
                    dlg.dismiss()
                    copyToClipboard(url, "已复制访问地址")
                }
            }
            t.attachPressFeedback(copyBtn, 0.98f)
            body.addView(copyBtn, LinearLayout.LayoutParams(-1, t.dp(44)))
        }
        dialog.setOnDismissListener { if (qrDialog === dialog) qrDialog = null }
        qrDialog = dialog
        dialog.show()
    }

    private fun showManualConnectDialog(t: UiTheme) {
        val dialog = createV9Sheet(t, "扫描连接设备") { dlg, body ->
            // Top scan hero card (matches V9 design draft .v8-auth-hero)
            val scanHero = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                background = t.rippleBox(t.well, 16, t.line, 1)
                setPadding(t.dp(16), t.dp(16), t.dp(16), t.dp(16))
            }
            val startScan = {
                dlg.dismiss()
                if (!TransferState.serverRunning) LanTransferService.start(activity)
                onRequestCameraPerm {
                    QrScannerDialog.show(activity, t) { rawQr ->
                        val cleaned = rawQr.trim().removePrefix("http://").removePrefix("https://").substringBefore("/")
                        val host = cleaned.substringBefore(":")
                        val port = cleaned.substringAfter(":", "18080").toIntOrNull() ?: 18080
                        if (host.isNotEmpty()) {
                            toast("已识别 $host:$port，正在连接…")
                            scope.launch {
                                val peer = LanTransferClient.probePeer(host, port)
                                if (peer != null) connectToPeer(peer)
                                else toast("无法连接到 $host:$port")
                            }
                        } else {
                            toast("未识别到有效的快传地址")
                        }
                    }
                }
            }
            scanHero.setOnClickListener { startScan() }

            val scanIco = FrameLayout(activity).apply {
                background = t.box(t.greenBg, 14)
                addView(ImageView(activity).apply {
                    setImageResource(R.drawable.ic_scan)
                    imageTintList = ColorStateList.valueOf(t.greenInk)
                }, FrameLayout.LayoutParams(t.dp(20), t.dp(20), Gravity.CENTER))
            }
            scanHero.addView(scanIco, LinearLayout.LayoutParams(t.dp(44), t.dp(44)).apply { bottomMargin = t.dp(8) })
            scanHero.addView(TextView(activity).apply {
                text = "扫描对方快传二维码"
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(t.ink1)
            })
            scanHero.addView(TextView(activity).apply {
                text = "对准另一台手机的二维码自动识别地址并连接"
                textSize = 11.5f
                setTextColor(t.ink3)
                gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = t.dp(3) })

            val scanBtn = TextView(activity).apply {
                text = "打开相机扫码"
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                setTextColor(t.onAccent)
                gravity = Gravity.CENTER
                background = t.rippleBox(t.green, 10)
                setPadding(t.dp(18), 0, t.dp(18), 0)
                setOnClickListener { startScan() }
            }
            scanHero.addView(scanBtn, LinearLayout.LayoutParams(-2, t.dp(36)).apply { topMargin = t.dp(12) })
            body.addView(scanHero, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = t.dp(12) })

            // Divider: "或手动输入 IP:Port"
            val divRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            divRow.addView(View(activity).apply { setBackgroundColor(t.line) }, LinearLayout.LayoutParams(0, 1, 1f))
            divRow.addView(TextView(activity).apply {
                text = "或手动输入 IP:Port"
                textSize = 11f
                setTextColor(t.ink3)
                setPadding(t.dp(8), 0, t.dp(8), 0)
            })
            divRow.addView(View(activity).apply { setBackgroundColor(t.line) }, LinearLayout.LayoutParams(0, 1, 1f))
            body.addView(divRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = t.dp(10) })

            val input = EditText(activity).apply {
                hint = "例如 192.168.1.105:18080"
                textSize = 14f
                typeface = Typeface.MONOSPACE
                setTextColor(t.ink1)
                setHintTextColor(t.ink3)
                background = t.box(t.well, 11, t.lineStrong, 1)
                setPadding(t.dp(12), t.dp(10), t.dp(12), t.dp(10))
                isSingleLine = true
            }
            body.addView(input, LinearLayout.LayoutParams(-1, t.dp(44)).apply { bottomMargin = t.dp(10) })

            // Quick-fill chips for recently discovered peers
            val knownPeers = TransferState.peers.values.filter { it.id != TransferState.deviceId }.take(3)
            if (knownPeers.isNotEmpty()) {
                val chipRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                chipRow.addView(TextView(activity).apply {
                    text = "最近："
                    textSize = 11f
                    setTextColor(t.ink3)
                }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = t.dp(6) })
                knownPeers.forEach { p ->
                    val addr = "${p.ip}:${p.port}"
                    chipRow.addView(TextView(activity).apply {
                        text = addr
                        textSize = 11f
                        typeface = Typeface.MONOSPACE
                        setTextColor(t.ink2)
                        background = t.rippleBox(t.well, 99, t.lineStrong, 1)
                        setPadding(t.dp(9), t.dp(4), t.dp(9), t.dp(4))
                        setOnClickListener {
                            input.setText(addr)
                            input.setSelection(addr.length)
                        }
                    }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = t.dp(6) })
                }
                val chipScroll = HorizontalScrollView(activity).apply {
                    isHorizontalScrollBarEnabled = false
                    addView(chipRow)
                }
                body.addView(chipScroll, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = t.dp(12) })
            }

            val okBtn = TextView(activity).apply {
                text = "发起连接"
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(t.onAccent)
                gravity = Gravity.CENTER
                background = t.rippleBox(t.green, 12)
                setOnClickListener {
                    val raw = input.text.toString().trim().removePrefix("http://").removePrefix("https://").substringBefore("/")
                    if (raw.isEmpty()) {
                        toast("请输入有效的 IP:Port")
                        return@setOnClickListener
                    }
                    dlg.dismiss()
                    if (!TransferState.serverRunning) LanTransferService.start(activity)
                    val host = raw.substringBefore(":")
                    val port = raw.substringAfter(":", "18080").toIntOrNull() ?: 18080
                    scope.launch {
                        val peer = LanTransferClient.probePeer(host, port)
                        if (peer != null) {
                            connectToPeer(peer)
                        } else {
                            toast("无法连接到 $host:$port")
                        }
                    }
                }
            }
            t.attachPressFeedback(okBtn, 0.98f)
            body.addView(okBtn, LinearLayout.LayoutParams(-1, t.dp(44)))
        }
        dialog.show()
    }

    fun checkPendingConnectDialog() {
        if (activity.isFinishing || activity.isDestroyed) return
        // Auto-dismiss QR sheet as soon as a peer/browser connects or initiates pairing
        if (qrDialog?.isShowing == true) {
            val curPeers = TransferState.peers.values.count { it.connected }
            val curWs = TransferState.connectedClientsCount
            if (TransferState.pendingConnectRequest != null || curPeers > qrOpenPeerCount || curWs > qrOpenWsCount) {
                dismissQrDialogIfShowing()
            }
        }
        val req = TransferState.pendingConnectRequest
        if (req == null) {
            showingConnectReq = null
            try { connectDialog?.dismiss() } catch (_: Exception) {}
            connectDialog = null
            return
        }
        if (showingConnectReq === req) return
        showingConnectReq = req
        try { connectDialog?.dismiss() } catch (_: Exception) {}
        try {
            val t = UiTheme(activity, false)
            val dlg = createV9Sheet(t, "收到直连请求") { d, body ->
                val hero = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    background = t.box(t.well, 16, t.line, 1)
                    setPadding(t.dp(16), t.dp(18), t.dp(16), t.dp(18))
                }
                val ico = FrameLayout(activity).apply {
                    background = t.box(t.greenBg, 14)
                    addView(ImageView(activity).apply {
                        setImageResource(R.drawable.ic_phone)
                        imageTintList = ColorStateList.valueOf(t.greenInk)
                    }, FrameLayout.LayoutParams(t.dp(22), t.dp(22), Gravity.CENTER))
                }
                hero.addView(ico, LinearLayout.LayoutParams(t.dp(46), t.dp(46)).apply { bottomMargin = t.dp(10) })
                hero.addView(TextView(activity).apply {
                    text = req.peerName
                    textSize = 15.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(t.ink1)
                })
                hero.addView(TextView(activity).apply {
                    text = "${req.peerIp} · 局域网 App ↔ App"
                    textSize = 12f
                    typeface = Typeface.MONOSPACE
                    setTextColor(t.ink3)
                }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = t.dp(3) })
                hero.addView(TextView(activity).apply {
                    text = "对方请求与本机建立快传通道。允许后，双方可互传文件与剪贴板文本。"
                    textSize = 12f
                    setTextColor(t.ink2)
                    gravity = Gravity.CENTER
                    setLineSpacing(t.dpf(2f), 1f)
                }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = t.dp(10) })
                body.addView(hero, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = t.dp(14) })

                val btnRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                val denyBtn = TextView(activity).apply {
                    text = "拒绝"
                    textSize = 14f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(t.redInk)
                    gravity = Gravity.CENTER
                    background = t.rippleBox(t.redBg, 12)
                    setOnClickListener {
                        if (!req.deferred.isCompleted) req.deferred.complete(false)
                        d.dismiss()
                    }
                }
                val allowBtn = TextView(activity).apply {
                    text = "允许连接"
                    textSize = 14f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(t.onAccent)
                    gravity = Gravity.CENTER
                    background = t.rippleBox(t.green, 12)
                    setOnClickListener {
                        if (!req.deferred.isCompleted) req.deferred.complete(true)
                        d.dismiss()
                    }
                }
                btnRow.addView(denyBtn, LinearLayout.LayoutParams(0, t.dp(44), 1f).apply { marginEnd = t.dp(8) })
                btnRow.addView(allowBtn, LinearLayout.LayoutParams(0, t.dp(44), 1f))
                body.addView(btnRow, LinearLayout.LayoutParams(-1, -2))
            }
            dlg.setOnCancelListener {
                if (!req.deferred.isCompleted) req.deferred.complete(false)
            }
            connectDialog = dlg
            dlg.show()
        } catch (e: Throwable) {
            android.util.Log.e("LanPerf", "Show connect dialog failed", e)
        }
    }

    private fun connectToPeer(target: PeerDevice) {
        invitingPeerIds.add(target.id)
        TransferState.notifyChanged()
        scope.launch {
            try {
                // If QR scan just started LanTransferService, wait briefly until our server & IP are ready
                if (!TransferState.serverRunning) {
                    LanTransferService.start(activity)
                    var waited = 0
                    while (!TransferState.serverRunning && waited < 1500) {
                        kotlinx.coroutines.delay(100)
                        waited += 100
                    }
                }
                val probed = LanTransferClient.probePeer(target.ip, target.port) ?: target
                val selfIp = TransferState.selectedIp ?: NetworkUtils.getLanIpv4Addresses().firstOrNull()?.ip ?: ""
                val (accepted, msg) = LanTransferClient.registerSelfToPeer(probed.ip, probed.port, selfIp)
                if (!accepted) {
                    toast(msg)
                    return@launch
                }
                val connectedPeer = probed.copy(
                    source = target.source,
                    pin = target.pin,
                    connected = true
                )
                TransferState.peers[connectedPeer.id] = connectedPeer
                LanTransferClient.ensurePeerWs(connectedPeer, forceReconnect = true)
                if (connectedPeer.pinRequired && connectedPeer.pin.isEmpty()) {
                    TransferState.notifyChanged()
                    showPeerPinDialog(connectedPeer)
                } else {
                    fetchRemoteFilesForPeer(connectedPeer, force = true)
                    TransferState.notifyChanged()
                }
            } finally {
                invitingPeerIds.remove(target.id)
                TransferState.notifyChanged()
            }
        }
    }

    private fun showPeerPinDialog(peer: PeerDevice) {
        val t = UiTheme(activity, false)
        val dialog = createV9Sheet(t, "输入对方访问 PIN 码") { dlg, body ->
            body.addView(TextView(activity).apply {
                text = "${peer.name} 开启了快传保护，请对照对方页面输入 4 位 PIN 码"
                textSize = 12f
                setTextColor(t.ink3)
                gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = t.dp(12) })

            val input = EditText(activity).apply {
                hint = "••••"
                textSize = 22f
                typeface = Typeface.MONOSPACE
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                letterSpacing = 0.36f
                gravity = Gravity.CENTER
                inputType = android.text.InputType.TYPE_CLASS_NUMBER
                setTextColor(t.ink1)
                setHintTextColor(t.ink3)
                background = t.box(t.well, 12, t.lineStrong, 2)
                isSingleLine = true
            }
            body.addView(input, LinearLayout.LayoutParams(-1, t.dp(50)).apply { bottomMargin = t.dp(14) })

            val okBtn = TextView(activity).apply {
                text = "验证并连接"
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(t.onAccent)
                gravity = Gravity.CENTER
                background = t.rippleBox(t.green, 12)
                setOnClickListener {
                    val code = input.text.toString().trim()
                    if (code.length < 4) {
                        toast("请输入 4 位数字 PIN 码")
                        return@setOnClickListener
                    }
                    dlg.dismiss()
                    scope.launch {
                        val ok = LanTransferClient.verifyPeerPin(peer.ip, peer.port, code)
                        if (ok) {
                            val authed = peer.copy(pin = code)
                            TransferState.peers[peer.id] = authed
                            LanTransferClient.ensurePeerWs(authed, forceReconnect = true)
                            fetchRemoteFilesForPeer(authed, force = true)
                            TransferState.notifyChanged()
                            toast("PIN 验证成功，已连接 ${peer.name}")
                        } else {
                            toast("PIN 码错误")
                        }
                    }
                }
            }
            t.attachPressFeedback(okBtn, 0.98f)
            body.addView(okBtn, LinearLayout.LayoutParams(-1, t.dp(44)))
        }
        dialog.show()
    }

    private fun fetchRemoteFilesForPeer(peer: PeerDevice, force: Boolean) {
        if (!force && !fetchingPeerIds.add(peer.id)) return
        scope.launch {
            try {
                val list = LanTransferClient.fetchPeerFiles(peer)
                if (list != null) {
                    TransferState.remoteFilesByPeer[peer.id] = list
                    TransferState.notifyChanged()
                }
            } finally {
                fetchingPeerIds.remove(peer.id)
            }
        }
    }

    private fun copyToClipboard(text: String, msg: String) {
        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("VPNHelper", text))
        toast(msg)
    }

    private fun toast(msg: String) {
        Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
    }
}
