# VPN Helper

免修改手机 Wi-Fi 代理的 Android 抓包流量转发助手。基于 `VpnService` + `hev-socks5-tunnel`（tun2socks）实现本地流量接管，将手机端流量透明转发到电脑端 Charles 或任意 `IP:Port`（支持 HTTP 代理、SOCKS5 代理及纯 TCP 透传）。

## 核心特性规划

- **免改 Wi-Fi 代理**：通过本地 VPN（TUN）接管流量，在 Wi-Fi 与蜂窝网络下均可直接转发到指定 `IP:Port`。
- **多模式转发**：
  - `HTTP 代理`（默认，适配 Charles / Fiddler / Whistle，走 `HTTP CONNECT` 隧道）
  - `SOCKS5 代理`
  - `TCP 直连转发`（纯端口透传）
- **域名还原（SNI / HTTP Host 嗅探）**：自动解析 TLS `ClientHello` SNI 与明文 HTTP `Host` 头，确保 Charles 中显示完整域名并命中按域名配置的 SSL Proxying 规则。
- **启动前连通性检测**：在开启 VPN 前通过物理网卡探测目标 `IP:Port` 的 TCP 连通性与代理握手状态，快速定位防火墙、同局域网或 Charles Access Control 拦截问题。
- **防 QUIC 漏抓**：支持屏蔽 UDP 443，强制 App 降级回 TCP HTTPS。
- **分应用代理（Per-App Proxy）**：支持全局或按指定 App 勾选代理（自动排除自身防止回环）。
- **多抓包工具证书助手**：统一收口为单入口安装向导，内置 Charles（`chls.pro/ssl`）、Fiddler（`FiddlerRoot.cer`）、mitmproxy（`mitm.it/cert/cer`）、Whistle（`rootca.pro`）、Proxyman（`proxy.man/ssl`）、Reqable（`reqable.com/ssl`）等预设，支持自定义 URL 与本地 `.cer/.pem/.crt` 导入拉起系统安装，附带 Android 7.0+ 证书信任限制说明。
- **轻量化悬浮球与快捷操作面板**：独立前台服务托管悬浮窗，平时贴边收起为半透明悬浮球（带状态角标），点击展开紧凑操作面板（不堆叠冗长域名流水，降低对目标 App 的遮挡），支持在目标 App 内直接：
  - 一键启动 / 停止 VPN 转发
  - 一键测试目标 `IP:Port` 连通性
  - 快速切换已保存的配置方案（Profile）
  - 快捷开关（屏蔽 UDP 443 / 切换全局或分应用）
  - 查看当前活跃连接与异常计数；点击外部或收起按钮折叠；拖动悬浮球到底部关闭区彻底关闭；主界面前台时自动隐藏
- **多配置方案 & 扫码/JSON 导入导出**：支持保存多组 `IP:Port` 配置一键/滑动切换；支持扫描 `http://ip:port` / `socks5://ip:port` 二维码快速填入，以及一键导入/导出 JSON 配置（含 Profile、分应用列表与直连绕过规则）。
- **直连绕过、代理鉴权与零落盘内存诊断**：支持可选用户名/密码鉴权、局域网默认直连及自定义域名/IP 绕过规则，提供系统下拉快捷磁贴（Quick Settings Tile）。抓包明细以电脑端抓包工具为主，手机端不持久化存储抓包流水，仅在设置内提供基于内存环形缓冲区（Ring Buffer，上限 50~100 条关键事件，停止转发自动清空）的连接诊断与常见失败原因归类（支持按需临时导出脱敏文本）。

## 仓库初始化说明

- 本仓库已配置 `.gitignore` 忽略本地参考目录 `qq-farm-code-helper/` 及 Android 构建/签名产物。
- 远端仓库：`https://github.com/qiaoyupi/vpn-helper.git`
