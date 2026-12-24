# AI-Video-Analyzer Web

Vue 3 工作台，支持上传、分析、证据回看与继续追问。在 `client` 目录运行以下命令。

```bash
npm ci
npm run dev
```

[免密钥演示](../README.md#快速体验) · [完整部署](../docs/local-setup.md) · [自动化测试](../docs/development.md)

开发服务器默认通过 Vite 代理访问 `http://localhost:9090`。后端地址不同时，在项目根目录 `.env` 中设置 `VITE_DEV_PROXY_TARGET`；前后端分开部署时设置 `VITE_API_BASE_URL`。
