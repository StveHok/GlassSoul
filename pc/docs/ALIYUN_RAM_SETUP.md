# 旧网关的阿里云 DNS 配置

当前 [Windows 插件](../README.md) 的局域网和 P2P 配对均无需域名、DNS 密钥或端口转发。以下字段只供需要维护原有 HTTP 网关的用户核对。

[旧版 DDNS 模块](../scripts/alidns_ddns.py)用 `PUBLIC_DOMAIN` 指定主机名，使用 `ALIYUN_ACCESS_KEY_ID`、`ALIYUN_ACCESS_KEY_SECRET` 读取授权。若继续维护该部署，只为自有域名配置单独的 RAM 子账号，并按需授权 `DescribeSubDomainRecords`、`AddDomainRecord`、`UpdateDomainRecord`。本地密钥放在 `pc/.env`，不要写入版本库、日志或截图。

`EMBEDDED_DDNS_ENABLED` 默认关闭。`--check-only` 会访问 DNS 和已配置的服务以检查状态。`--once`、`--daemon` 和启用内嵌 DDNS 都可能将本机 IPv6 地址写入公网 AAAA 记录。仓库只保留兼容模块，不提供公网部署流程。
