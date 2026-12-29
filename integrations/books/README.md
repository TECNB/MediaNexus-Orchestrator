# MediaNexus 书库集成（简化架构）

架构：**1 个业务容器（`oracle-books-worker`）+ 2 个纯壳常驻浏览器容器（`oracle-kxo-browser`、`oracle-zlibrary-browser`）**。

## 容器职责与网络边界

- **`oracle-kxo-browser` / `oracle-zlibrary-browser`**（`browser/`）
  - 仅运行 `Xtigervnc + openbox + noVNC + Chromium (--user-data-dir=/profile --remote-debugging-port=9222) + cdp_proxy.py (:9223)`。
  - noVNC 仅绑定宿主机回环：`127.0.0.1:16086`（KXO）、`127.0.0.1:16087`（Z-Library）。
  - CDP 代理仅在 Docker 内网 `oracle-books` 可达，绝不映射宿主机端口。
  - 宿主机登录目录沿用 `/srv/media/books/oracle-books-browser` 与 `/srv/media/books/oracle-zlibrary-browser`，日常 `./deploy.sh --books` 绝不重启浏览器容器。
- **`oracle-books-worker`**（`Dockerfile`、`install.sh`）
  - 通过 Playwright `connect_over_cdp` 在常驻浏览器默认登录上下文中开启临时 tab 执行检索/选版/取链或下载，完成后仅关闭临时 tab，并用进程内锁避免同源并发冲突。
  - 以只读方式挂载 `/srv/media/books-shelf-auth`（`komga.json`、`grimmory.json`、`suwayomi.json`），内网直连 `oracle-komga:25600`、`oracle-grimmory:6060`、`oracle-suwayomi:4567`。
  - 保留 5 条安全底线：防重复扣额（库存 + `.intent` + 单卷显式二次确认）、不覆盖已有文件与阅读进度、EPUB 完整性与 SHA-256 校验、书架/Suwayomi 刷新失败仅重刷不重下、凭据与内网地址严格隔离。

## 部署命令

- 首次或按需拉起常驻浏览器：`./deploy.sh --books-browsers`（或在远端执行 `integrations/books/browser/install.sh [all|kxo|zlibrary]`）
- 日常更新书库 worker：`./deploy.sh --books`（可与 `--backend --frontend` 自由组合，不碰浏览器容器）
