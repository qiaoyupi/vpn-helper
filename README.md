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
- **Charles 证书引导**：支持通过已配置的代理下载 `chls.pro/ssl` 证书并拉起系统证书安装界面，附带 Android 7.0+ 证书信任限制检测提示。
- **多配置方案 & 实时日志**：支持保存多组 `IP:Port` 配置一键切换，提供轻量级实时连接日志与通知栏快捷停止。

## 仓库初始化说明

- 本仓库已配置 `.gitignore` 忽略本地参考目录 `qq-farm-code-helper/` 及 Android 构建/签名产物。
- 远端仓库：`https://gitee.com/qiaoyuJoe/vpn-helper.git`
