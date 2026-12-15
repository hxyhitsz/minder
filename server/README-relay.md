# 中转站（VPS）服务端

跑在自建 VPS 上的两个脚本，手机与 Mac 之间的数据都经过它。

```
手机 App ──HTTPS(token)──> :8090 server.py ──> tasks.db (SQLite)
                                 │
                                 ├── /market   ← market.py 定时写入行情
                                 ├── /holdings ← 手机上传持仓
                                 ├── /watchlist/ strategy / rules / skill / review
                                 └── /alerts   ← 盯盘提醒
```

## 文件

| 文件 | 作用 | 部署位置 |
|---|---|---|
| `server.py` | HTTP 中转服务（任务、待办、行情、持仓、策略、提醒） | `/opt/taskhub/server.py` |
| `market.py` | 每 30 分钟拉行情（Yahoo + FT 基金净值），写快照并上传 | `/opt/taskhub/market.py` |
| `watchlist.json` | 默认自选（手机可在 App 内改写，改后以服务端为准） | `/opt/taskhub/watchlist.json` |

## 运行环境

- systemd 单元 `taskhub.service`，环境变量里带 token / 端口 / 数据库路径：

```
Environment=TASKHUB_TOKEN=<relay token>
Environment=TASKHUB_PORT=8090
Environment=TASKHUB_DB=/opt/taskhub/tasks.db
```

- 行情定时器 `market.timer`（每 30 分钟 + 开机 2 分钟后跑一次）：

```
systemctl enable --now market.timer
```

- `market.py` 依赖本机 mihomo（`127.0.0.1:7890`）访问 Yahoo / FT。

## 部署

```bash
scp -P <ssh-port> server/server.py   root@<your-vps-host>:/opt/taskhub/server.py
scp -P <ssh-port> server/market.py   root@<your-vps-host>:/opt/taskhub/market.py
ssh -p <ssh-port> root@<your-vps-host> 'systemctl restart taskhub && systemctl status taskhub --no-pager | head -5'
```

改完 `market.py` 不需要重启服务，下一次定时触发生效；想立刻看效果：

```bash
ssh -p <ssh-port> root@<your-vps-host> '/opt/taskhub/market.py'
```

## 接口一览

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/tasks?after=` | 手机/Agent 拉任务队列 |
| POST | `/tasks` | 派活 |
| POST | `/claim` `/status` | Agent 取任务、回报结果（含 DSH 会话） |
| GET/POST | `/todos/doc` `/todos/ops` `/todos/sync` | 待办同步 |
| POST | `/push` | 推送一条笔记/结果 |
| POST | `/extract` | 服务端解析分享链接 |
| GET/POST | `/market` | 行情快照（`/market/refresh` 立即重抓） |
| GET/POST | `/holdings` | 持仓 |
| GET/POST | `/watchlist` | 自选 |
| GET/POST | `/virtual` | 虚拟持仓 |
| GET/POST | `/strategy` | 投资策略（自由文本） |
| GET/POST | `/rules` | 结构化盯盘规则（可选，快速通道） |
| GET/POST | `/review` | 最近一次复盘 |
| GET/POST | `/skill` | 投资 Agent 的技能包 |
| GET/POST | `/alerts` | 盯盘提醒；`/alerts/ack` 标已读 |

所有请求带 `X-Token` 头，token 与 `taskhub.service` 里的一致。

## 注意

- 数据库 `tasks.db` 里有任务与提醒历史，**不要放进 git**。
- token、nginx basic auth、SSH 密码都不要写进仓库（这份 README 里也不写）。
- 手机端「自选/持仓/虚拟/策略」都会覆盖服务端对应记录，服务端以最后一次写入为准。
