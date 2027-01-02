# Norhaven

自己的服务和通知，放在一个安卓 App 里管理。用哪个就加哪个，都不是必需的。

- **邮件**：接入 [ClawEmail](https://github.com/dear7575/ClawEmail)，收发邮件、一键复制验证码、管理邮箱和 Duck 地址。
- **Mailpit**：直接连接自建的 Mailpit，按地址查看邮件，新邮件即时提醒。
- **服务器**：接入 Komari，查看节点状态、地图和历史曲线，掉线时提醒；登录后还能管理节点、流量和延迟监测。
- **反向代理**：登录 Nginx Proxy Manager，管理站点、证书和访问控制，证书快到期或站点出错时提醒。
- **订阅管理**：接入 Sub-Store，管理订阅、组合订阅和文件，流量快用完或快到期时提醒。
- **网址监测**：由 Norhaven 服务器定时打开你的网站，打不开、太慢或证书快到期时提醒。
- **容器管理**：看各台机器上的 Docker 容器，启动、停止、重启、看日志和更新镜像，容器出问题时提醒。
- **网盘**：连接 OpenList，浏览、上传和下载文件，邮件附件可以直接存进去。
- **自动处理**：按你定的规则启动容器、续期证书或运行脚本，默认先问你再执行。
- **AI 助手**：连接自己的模型，默认关闭。“聊天”什么都能问，可以发图片和文件；“Norhaven”能用 App 里的功能，修改前先问你。
- **续费提醒**：登录 Renewlet，管理各种订阅和续费日期，查看日历和花费统计。
- **通知和脚本**：接收脚本和其他软件的通知，兼容 Telegram Bot 接口；脚本自带的机器人菜单可以直接在 App 里操作。

```text
安卓 App ──→ Norhaven 服务器 ──→ ClawEmail、Mailpit、Komari、Nginx Proxy Manager …
```

服务器只有接口，没有网页。它替 App 保管各个模块的登录信息、转发操作，并在有新邮件或出问题时推送到手机。各个模块只要服务器能访问就行，不需要开放到公网。

## 从 2.x 升级

3.0 起，邮箱功能和网页版搬到了 [ClawEmail](https://github.com/dear7575/ClawEmail)，这里只剩 App 和一个小服务器。

- 原来的服务器换成 ClawEmail 的镜像继续用，数据不变，做法见 ClawEmail 的说明。
- Norhaven 3.0 装在另一个目录，从空白开始，不读取旧数据库；模块在 App 里重新添加；脚本也要重新添加，并换上新的地址和 Token。
- `ghcr.io/dear7575/norhaven:latest` 停在 2.7.1，不会自动变成 3.0。
- App 3.0 只能连接 Norhaven 3.0 的服务器，2.7.1 则不能连接 3.0，所以先把服务器装好再更新 App。App 可以直接覆盖安装，打开后填写新服务器的地址和密码，再添加“邮件”；原来的服务器不再给这台手机推送。

## 部署服务器

需要 Docker。新建一个目录，放入本仓库的 [docker-compose.yml](docker-compose.yml) 和 [.env.example](.env.example)：

```bash
cp .env.example .env
# 修改 .env：填写 ADMIN_PASSWORD 和 CREDENTIAL_ENCRYPTION_KEY
docker compose up -d
curl http://127.0.0.1:3080/health
```

| 设置 | 内容 |
|---|---|
| `ADMIN_PASSWORD` | 必填，App 登录时使用。留空或使用旧默认值 `admin@123456` 时拒绝启动 |
| `CREDENTIAL_ENCRYPTION_KEY` | 必填，至少 16 位的随机值，用来加密各个模块的登录信息。请另外保存一份；更换后服务器会拒绝启动，丢失后只能清空数据重新添加 |
| `HOST_PORT` | 对外的端口，默认 `3080` |
| `DATA_DIR` | 数据保存的位置，默认 `./data` |
| `LOG_LEVEL` | 日志详细程度，默认 `info` |

App 只接受 `https` 地址，所以前面要有反向代理。把域名转发到这个端口即可。

**地址怎么填**：模块装在同一台机器上时，用 `http://host.docker.internal:<端口>`；在组网内时，用组网的内网地址。

**安全**：

- 建议域名只在组网内能访问；端口不要直接开放到公网。同一来源 5 分钟内输错 10 次密码会被暂时限制。
- 密码只能放在请求头里，不能放在网址里。App 只在登录时用一次密码，换成这台手机自己的 Token；手机丢了，在“登录的手机”里退出它就行。
- 只放行 App 用到的接口，其他一律拒绝。在 App 里做过的修改保留 90 天记录，不包含邮件内容、密码和 Token。
- 密钥不要和数据库备份放在一起。

**备份**：在 App 的“设置 → 备份”里设好备份密码，可以每天自动备份到服务器的数据目录和 WebDAV。备份用你的密码加密，换了服务器或 `CREDENTIAL_ENCRYPTION_KEY` 也能恢复；忘了备份密码就打不开。

更新：

```bash
docker compose pull
docker compose up -d
```

自己构建镜像：`docker build -t norhaven .`

## 安卓 App

`android/` 是原生安卓客户端（Kotlin + Jetpack Compose，支持安卓 10 及以上），填写服务器地址和 `ADMIN_PASSWORD` 登录。

- 服务器地址必须是 `https`。登录后手机里只保存自己的 Token，用系统密钥库加密，不保存后台密码。
- “设置 → 登录的手机”列出每台手机，可以改名和退出；退出后马上失效，其他手机不受影响。
- 连不上服务器时，总览显示上次的内容并写明时间，只能看不能改。这些内容加密存在手机里，不包括邮件正文和密码，退出登录时删除。
- 功能按模块分开：邮件（ClawEmail）、Mailpit、Komari、Nginx Proxy Manager、Sub-Store、Renewlet、网址监测、容器管理、网盘（OpenList）和脚本，用哪个就加哪个。除了邮件、网址监测和容器管理，同一种可以加多个。
  - 在总览底部点“添加模块”，或在“设置 → 模块”里点右上角的加号。
  - 停用：不显示、不读取，也不提醒，登录信息保留。移除：连登录信息一起删掉。两种都不影响服务本身。
  - 模块保存在服务器上，所有手机一致。
- 总览是一张看板，每个模块一张卡片，显示最近的邮件和验证码、通知、要处理的问题、服务器状态、流量和快到期的续费。底部的“编辑看板”可以换顺序、关掉卡片、选择显示几条。
  - “需要处理”里的事项左滑或长按可以忽略，点开列表能恢复；解决后再次出现，或变得更严重时会重新提示。忽略只影响这台手机。
- 点左上角的名称切换模块。底部栏是当前模块的页面，只有图标，长按显示名称；最后一个齿轮是这个模块自己的设置，右边的加号新建当前页面的内容。在页面上左右滑动也能切换到相邻的一页。
- 列表右上方的按钮用来筛选和排序，按钮上写着现在的范围；筛选后变成蓝色，点叉恢复全部。
- 邮件、通知和 Duck 地址这类列表，短滑露出按钮，滑过半行松手直接执行删除。删除后底部倒数 5 秒，点“撤销”就放回来；倒数结束、再删下一个或离开 App 时才真正删除。站点、订阅、账号和清空等影响较大的操作仍然先确认。
- 点左上角的图标进入 App 的设置：模块、通知、外观、桌面图标、指纹解锁和退出登录。“设置 → 模块”还可以调整顺序，选择打开 App 时先显示哪一个。
- 模块和脚本的设置里可以换图标和颜色：250 多个图标可以搜，也可以用表情、相册里的图片或网站自己的图标，颜色能自己调；没选过的脚本会自动分到不同的颜色，红色只留给告警。
- 有新版本时，打开 App 会提醒，也可以在“设置 → 关于”里检查、下载和安装。有没有新版本由 Norhaven 服务器去查，服务器连不上 GitHub 时，在“网络代理”里设置代理；安装包由手机直接从 GitHub 下载，不占服务器流量。手机连不上 GitHub 时，可以点“从服务器下载”，同一个版本服务器只从 GitHub 取一次，有新版本后删掉旧的。
  - 安装由系统完成，每次都要确认；第一次还要允许 Norhaven 安装应用。登录和设置会保留。
  - 服务器镜像不能在 App 里更新，版本较旧时“关于”里会提示。
- 总览上的搜索会搜全部已添加的模块和通知，结果按模块分开；进到某个模块后，搜索只搜这个模块。
- 下拉栏按钮有验证码、服务器、写邮件和暂停提醒 1 小时，在“设置 → 下拉栏按钮”里添加。锁屏时不显示内容，要先解锁；暂停提醒只管这台手机，通知照样收进通知栏。
- 在别的 App 里点“分享”选 Norhaven，会先显示能做什么，点了才会打开对应的页面或上传。
- 桌面组件有总览、通知、邮件、Mailpit、验证码、节点走势、单个节点、服务器、站点、流量、续费和快捷操作，只列出添加了的模块能用的。在“设置 → 桌面组件”里添加；有的手机桌面不让 App 直接添加，这时长按桌面空白处，从组件列表里添加。
  - 背景可以选玻璃（半透明带白色细边，透明程度可以滑动调到 90%）、流光（和玻璃一样透明，带彩色的边，也可以换成自己的图片）、纯色或全透明。玻璃、流光和纯色的颜色跟随系统，也能固定深浅；安卓 12 起可以从壁纸取色。安卓不让组件读取后面的壁纸，所以只有用图片时边缘有折射，玻璃没有折射和磨砂效果。用图片时可以拖动、缩放，框选要用的区域，方形和长条的组件各选一块。图片缩小后只存在手机里，不上传，也不在备份里。
  - 节点走势、单个节点、流量和快捷操作可以选显示什么：长按组件，或在“设置 → 桌面组件”里选。快捷操作里能放脚本菜单。
  - 收到推送、离开 App 时更新，另外每半小时更新一次；点总览右上角可以马上刷新。连不上服务器时保留原来的数字并写明上次更新的时间。
  - 邮件、Mailpit 和验证码组件可以直接复制一小时内的验证码。不想让别人看到时打开“隐藏内容”，邮件、通知、验证码和续费就只显示数量；开了指纹解锁时默认隐藏。
  - 显示的内容加密存在手机里，退出登录后清除。
- 接入邮件：先部署 [ClawEmail](https://github.com/dear7575/ClawEmail)，再到“添加模块”填写它的地址和管理密码。
  - 地址填 ClawEmail 的域名就行，这样还能在 App 里打开网页版。两边装在同一台机器上、不想经过域名时，填 `http://host.docker.internal:3000`。
  - 可以收发和清理邮件，一键复制验证码，管理 Claw 账号、子邮箱和 Duck 地址，修改收信和 Telegram 设置。
  - 新邮件由服务器即时发现并推送；在网页上读过或删除后，手机上的提醒也会收起。
  - ClawEmail 的管理密码改了以后，会提醒重新填写。
- 接入 Komari：在“添加模块”里添加，有两种方式，之后可以随时换。设了几条延迟监测，就分开显示几条。节点列表画出最近 1 小时的延迟和网速：延迟每 5 分钟一根柱子，有不通时标成橙色。停在节点页面时每 5 秒刷新一次，可以在 Komari 的设置里改。
  - 告警规则在模块设置里：离线、硬盘、本月流量、内存和 CPU 各设一条，默认是离线 2 分钟、硬盘和流量 85%、内存和 CPU 95% 持续 10 分钟。同一件事只提醒一次，恢复后再发一条。节点页里可以给某一台单独设规则、改提醒方式，或暂停一段时间。
  - 节点页的“关联”把它和续费、站点、脚本连在一起。名称相近或转发到这台地址的会先选好，确认后才生效。续费项目里会显示到期后受影响的服务器和站点。
  - 只查看：填写域名，站点不公开时再填 API Key。密钥只保存在服务器上，由服务器去读取。
  - 登录管理：填写管理员的用户名和密码，开了两步验证时再输入验证码。可以新增、修改、排序和删除节点，获取接入命令，设置和校准流量，管理延迟监测，修改站点设置和 Komari 自己的通知，查看登录设备和日志。密码加密保存在服务器上，用来到期后自动重新登录；开了两步验证时，大约每 30 天要再输一次验证码。终端、远程执行命令、文件管理、插件和主题仍然在网页上操作。
- 接入 Nginx Proxy Manager：填写后台地址、邮箱和密码；开了两步验证时接着输验证码，也可以直接粘贴 Token。
  - 可以新增、修改、启用停用和删除代理站点、重定向、端口转发和 404 站点，申请、续期和上传证书，管理访问控制、用户和默认站点，查看日志。
  - 密码只用来登录一次，不保存；服务器加密保存 30 天有效的 Token，并每天自动续期。App 不保存任何一项。
  - 所有请求都由服务器转发，只放行 App 用到的接口。请把地址填成服务器能访问的内网地址，不需要把 Nginx Proxy Manager 的后台开放到公网。
  - App 自己正在使用的站点不能停用、删除或改动转发，由服务器判断并拒绝。
  - 证书快到期、站点配置出错、登录失效或连不上时会发通知，同一件事只提醒一次。
- 接入 Sub-Store：后台地址要带上部署时设置的 `SUB_STORE_FRONTEND_BACKEND_PATH`，例如 `https://sub.example.com/后台路径`，也可以粘贴网页的一键配置链接。
  - 后台路径相当于密码，只加密保存在服务器上，不会传给手机；GitHub Token 同样只显示有没有设置。
  - 后台填的是内网地址时，再填一个客户端能打开的域名，用来生成分享链接。只需要把 `/share/` 开放到公网。
  - “没查到流量”表示机场拒绝了这次查询或太慢，不影响订阅使用。
  - 标签和归档需要较新的 Sub-Store。旧版本上标签由 Norhaven 代为统计和修改，归档会提示先升级，不会当成彻底删除。
  - 整库备份和恢复、从文件导入要到网页上操作。
- 接入 Renewlet：填写地址、邮箱和密码。
  - 首页显示未来 30 天要付多少、快到期的三项和全部项目，每项下面的细条是这个周期还剩多少时间。
  - 可以新增、修改、续费、暂停和删除项目，查看日历和花费统计，修改分类、付款方式、货币、提醒设置和各个提醒渠道，管理只读 Token、日历订阅和公开状态页，把项目导出成 JSON 文件。
  - Renewlet 的登录 30 天后到期，服务器用加密保存的密码自动重新登录。开了两步验证时不能自动登录，到期后会通知你再输一次验证码，这期间仍然可以查看和收到续费提醒。
  - 登录后会在 Renewlet 里创建一个名为 Norhaven 的只读 Token，用来在登录到期或接口变化时继续查看；移除模块时会一起删除。
  - 也可以只填只读 Token，这时只能查看。Renewlet 开启了人机验证（Turnstile）时只能用这种方式。
  - 多种货币按当天汇率换算，由服务器从 Frankfurter、FloatRates 或 Exchange API 读取，请求里不带你的任何内容。
  - 快到期的提醒按 Renewlet 里设置的提前天数发送，不需要在 Renewlet 里另外配置渠道。
  - 通行密钥、单点登录、AI 识别、导入和云备份、账号和用户管理、程序更新要到网页上操作。
- 接入 Mailpit：填写 Norhaven 服务器能访问的内网地址，例如 `http://mailpit:8025`；设置了访问验证时再填用户名和密码。不需要把 Mailpit 开放到公网。
  - 不用先建邮箱，发到哪个地址，“地址”页里就会出现哪个地址。可以按地址、未读和验证码筛选，搜索，下载附件，删除一封或清空。删除和清空的是 Mailpit 里的原邮件。
  - 收件箱顶部显示最近 7 天每天收到几封，点开可以看两周的数量、总数和收信最多的地址；只统计 Mailpit 里还保留着的邮件，最多往前翻 3000 封。
  - 新邮件由服务器即时发现并推送，提醒方式在模块设置里改。
  - ClawEmail 同步的是同一个 Mailpit 时，这些邮件在 App 里只由 Mailpit 模块显示和提醒，不会在“邮件”里再出现一次；ClawEmail 的网页版不变。没有添加这个模块时，仍然显示在“邮件”里。
  - 地址列表和验证码筛选只统计最近 500 封邮件。
- 网址监测：添加模块时不用填任何东西，再把要监测的网址加进去。
  - 检查由 Norhaven 服务器发出，每 1、5 或 30 分钟一次。填 `IP:端口` 时只检查连不连得上。还可以要求网页里有某几个字，或超过几秒算异常。
  - 能看到近 24 小时和 30 天的情况、响应时间、断开记录和证书还剩几天。反向代理里的站点可以一次全部加进来。
- 容器管理：添加模块时不用填任何东西，再到“机器”页添加机器，把生成的命令拿到那台机器上运行。
  - 命令会启动一个叫 `norhaven-agent` 的容器，用的就是 Norhaven 的镜像。它主动连 Norhaven 的地址，不开端口。目前只支持 x86 机器，每台机器装一个。
  - 它要访问那台机器的 `/var/run/docker.sock`，权限相当于管理员，所以只装在自己的机器上。程序里只有查看、日志、启动、停止、重启和更新，没有执行命令、新建和随意删除。启动停止、更新可以分别不允许，写在那台机器上，App 和服务器都改不了。
  - 环境变量不会上报。日志里像密码、Token 的内容先遮住再传，靠规则识别，不保证全部认得出；服务器不保存日志。
  - 更新时先下载新镜像，再用原来的端口、数据、网络和设置启动新容器，连续正常 30 秒才算成功，否则自动换回旧的。新版如果改过数据格式，换回后旧版也可能打不开，重要的数据先备份。
  - 有没有新镜像每天查两次，只显示在列表里。要登录才能查看的镜像仓库查不到；本机构建、固定在某个版本、由 Swarm 管理的容器不能更新。
  - 卸载：在 App 里移除机器后它会自己卸载，也可以在那台机器上运行 `docker rm -f norhaven-agent`。
- 网盘：填 OpenList 的地址和账号密码，开了两步验证的再输验证码，也可以改用令牌。建议在 OpenList 里单独建一个用户，只给需要的权限。
  - 下载时手机直接从 OpenList 或它背后的网盘取，不经过 Norhaven。连不上时才问你要不要由服务器转发。OpenList 的地址填的是内网地址时，再填一个手机能访问的域名。
  - 上传时手机先传给 Norhaven，边收边传给 OpenList，不占服务器的硬盘。手机上没有 OpenList 的登录信息。前面有反向代理时，要允许足够大的上传。
  - 邮件附件由服务器直接存进网盘，单个最大 40 MB。自动存附件只支持 Mailpit 收到的邮件。
  - 搜索要先在 OpenList 的后台建立索引；容量只有部分存储会提供。
- 告警合并：节点离线时，关联到它的网址、脚本和容器小程序跟着出问题，只发一条，写明影响了哪些；恢复时也只说一次。点通知里的“看经过”能看到先后顺序。网址打不开时最多先等 90 秒，看节点是不是也离线了；没有关联节点的网址不受影响。
- 大屏：点总览最下面的“大屏”，手机横过来放在桌上当看板，屏幕一直亮着，建议插上电源；返回键或点一下屏幕后按“退出”离开。
- AI 助手：在“设置 → AI 助手”里填接口地址和密钥，支持 OpenAI 兼容和 Anthropic 两种接口，密钥加密存在服务器上。
  - “聊天”只发送你输入的内容和文件，不带 App 和服务器里的内容。文件只在服务器的内存里转手，不保存。
  - “Norhaven”会按问题读取已添加模块的内容，发给你连接的模型，其中包括 IP、邮件和验证码；密码、密钥和 Token 会遮住，这是按规则识别的，不保证认出每一种写法。每次发出的全文可以在“发送记录”里看，保留 30 天。
  - 查看和标为已读直接做；修改、执行、发送和删除都要你在 App 里确认，由服务器检查，改提示词也绕不过去。登录服务、查看密码和密钥它做不了。模型要支持工具调用，选模型时会测试。
  - 对话加密存在手机里，不上传到服务器；用量按天记在服务器上。
- 自动处理：在“设置 → 自动处理”里建规则，写明“如果、并且、就”。服务器每分钟判断一次，条件从不满足变成满足才触发，每条规则有每天的次数上限。
  - 新规则默认“先问我”：先发通知，在 App 里点“执行”才做，24 小时不理就作废。改成“直接执行”后不再问。失败时默认停用这条规则并通知。
  - 能做的只有通知、启动、重启或更新容器、续期证书、按脚本菜单里的按钮，没有删除类操作。脚本自己要求确认的，停在确认那一步，由你在脚本里按。
  - 你在 App 里手动停的容器不会触发“容器停了”。模块没有连上时不判断，等连上再说。
  - “夜里不响”打开后，设定的时间里除了节点离线都静音，对登录的全部手机有效，通知照样收进通知栏。
- 失联检查：Norhaven 停了或断网时自己发不出提醒，可以让另一台机器每分钟看一次，连续 3 次连不上就直接通知手机。
  - 在“设置 → 失联检查”里添加，把生成的命令拿到那台机器上运行。那台机器不能和 Norhaven 是同一台，要打得开 Norhaven 的地址，并能访问 `fcm.googleapis.com`。
  - 那台机器上只有检查用的 Token，看不到任何内容。只有用系统推送的手机能收到。
- 每日简报：每天早上汇总快到期的续费、证书、离线的节点和打不开的网址，没事时可以不发。默认关闭。
- 备份：里面有模块、脚本、告警规则、关联和 App 的排列。WebDAV 填 OpenList 平时打开的地址就行，账号要打开 WebDAV 的读取和管理权限。只会删除 Norhaven 自己的旧备份。恢复会替换现在的内容。
- 问题记录：App 闪退或内容读不出来时记在“设置 → 关于 → 问题记录”里，只存在手机上，地址、密码和 Token 会先去掉。
- 接收其他通知：在“添加模块”里添加脚本。原来用 Telegram Bot 的脚本，把 `https://api.telegram.org` 换成 `https://<你的域名>/api/tg`，再换掉 Token 即可，Chat ID 不用改。其他软件可以把 JSON 发到 `https://<你的域名>/api/notify/<Token>`，例如 `{"title":"备份完成","message":"1.2 GB"}`，加上 `"alert": true` 按告警处理。
- 通知排版：文字通知里的“名称：内容”、小标题和验证码会自动排好。Webhook 的 `message` 可以写 Markdown，有标题、粗体、链接、代码块或表格时自动识别；也可以加上 `"format": "markdown"` 写明，或用 `"format": "text"` 照原文显示。
- 使用脚本的菜单：脚本如果带 Telegram 机器人菜单，并用长轮询（`getUpdates`）收指令，改好上面的接口地址和 Token 后，菜单会作为一个模块出现在 App 左上角的切换列表里，脚本不用另外开端口。打开时 App 发送 `/start`，再把脚本返回的标题、表格和按钮排成原生页面；内容和按钮都由脚本决定，改了脚本不用更新 App。支持 `sendMessage`、`sendRichMessage`、`editMessageText`、`editMessageReplyMarkup` 和 `answerCallbackQuery`，不支持 Webhook 方式的机器人。脚本没有连上时操作不会排队，恢复后也不会补执行。
- 新邮件通知默认走系统推送（谷歌服务），没有常驻通知。手机需要有谷歌服务，手机和服务器都要能连接 `fcm.googleapis.com`；服务器需要走代理时，在“设置 → 网络代理”填写。内容端到端加密。推送不可用时，设置里会显示原因，并改为每 15 分钟检查一次。“设置 → 推送记录”列出最近收到的推送，可与服务器日志里的通知编号对照。
- 没有谷歌服务的手机可在“设置 → 接收方式”改为“常驻连接”：通过与服务器的长连接（`/api/events`）送达，但通知栏会一直有一条常驻通知，并需要允许后台运行和自启动。
- “验证码上岛”使用安卓 16 的实时通知，显示在哪里、是否显示由手机系统决定；可在邮件模块设置里的“验证码”发送示例通知试一下。

构建需要 JDK 17 和 Android SDK：

```bash
cd android
./gradlew testDebugUnitTest assembleRelease
```

合并到 `main` 且改动了 `android/` 时，GitHub 会自动构建，并把新版本的安装包放到 [Releases](https://github.com/dear7575/Norhaven/releases)。发布前先在 [CHANGELOG.md](CHANGELOG.md) 里写好这个版本的更新说明，发布页和 App 都显示它。

自己构建时，安装包在 `android/app/build/outputs/apk/release/`。默认使用本机调试签名；正式签名通过环境变量 `NORHAVEN_KEYSTORE`、`NORHAVEN_KEYSTORE_PASSWORD`、`NORHAVEN_KEY_ALIAS`、`NORHAVEN_KEY_PASSWORD` 提供。换签名后需要先卸载旧版才能安装。

也可以在 Actions 的 Android 里手动运行，完成后在运行页面底部下载 `norhaven-android`。要用正式签名，先在仓库的 Settings → Secrets and variables → Actions 填写：

| 名称 | 内容 |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | 签名文件转成的 Base64 文字 |
| `ANDROID_KEYSTORE_PASSWORD` | 签名文件的密码 |
| `ANDROID_KEY_ALIAS` | 签名的别名 |

没有填写时，下载到的是 `norhaven-android-test`，只能用来检查能否构建。构建时会核对签名，与已发布的版本不一致就会失败；自己 fork 后使用别的签名时，需要改掉 `android.yml` 里的 `EXPECTED`。

## 接口

除了 `/health` 和脚本使用的两个地址，都要带请求头 `X-Device-Token: <手机的 Token>` 或 `X-Admin-Password: <ADMIN_PASSWORD>`。失联检查用的 `/api/watch/` 和容器小程序用的 `/api/docker/` 只认它们自己的 Token。

```http
GET    /health
GET    /health/sync
GET    /api/server                      # 名称和版本，App 用来确认连对了服务器
GET    /api/app/releases                # App 发布过的版本和更新内容
GET    /api/app/releases/{版本}/apk     # 转发安装包，手机连不上 GitHub 时用

GET    /api/devices                     # 登录的手机
POST   /api/devices                     # 用密码换一个手机 Token
PATCH  /api/devices/{id}
DELETE /api/devices/{id}                # current 是正在用的，others 是其他全部

GET    /api/hub/overview                # 已接入的模块和它们的状态
GET    /api/hub/services
POST   /api/hub/services                # 添加只查看的 Komari
PUT    /api/hub/services/{id}
POST   /api/hub/services/test           # 检查地址和密钥能否连上
POST   /api/hub/services/login          # 登录或修改一个模块，需要验证码时返回编号
POST   /api/hub/services/login/{编号}    # 提交两步验证的验证码
PATCH  /api/hub/services/{id}           # 启用或停用，停用后不读取也不提醒
DELETE /api/hub/services/{id}
*      /api/hub/services/{id}/api/*     # 转给对应模块，只放行写明的接口
GET    /api/hub/services/{id}/files/{邮件}/{附件}
GET    /api/hub/services/{id}/actions   # 在 App 里做过的修改
GET    /api/hub/services/{id}/nodes/{节点}/history  # Komari 节点的历史曲线
GET    /api/hub/services/{id}/trends                # Komari 全部节点最近 1 小时的延迟和网速
GET    /api/hub/services/{id}/alerts                # 告警规则
PUT    /api/hub/services/{id}/alerts
PUT    /api/hub/services/{id}/nodes/{节点}/alerts   # 一个节点单独的规则和提醒方式
POST   /api/hub/services/{id}/nodes/{节点}/pause    # 暂停提醒
GET    /api/hub/incidents/{id}          # 一次离线的经过和受影响的
GET    /api/hub/jobs/{编号}              # 较慢操作的结果

GET    /api/notices
POST   /api/notices/read
DELETE /api/notices/{id}
GET    /api/notice-sources
POST   /api/notice-sources
PATCH  /api/notice-sources/{id}
DELETE /api/notice-sources/{id}
POST   /api/notice-sources/{id}/token
POST   /api/notice-sources/{id}/test
GET    /api/notice-sources/{id}/picture
POST   /api/notice-sources/{id}/site-icon  # 取网站的图标，不填网址时取这个服务自己的
POST   /api/notice-sources/{id}/menu    # 打开脚本的菜单，或按下按钮
GET    /api/notice-sources/{id}/menu/{页面}
GET    /api/events                      # 实时事件，空闲时每 50 秒发送心跳

GET    /api/links                       # 节点和续费、站点、脚本的关联
PUT    /api/links
PUT    /api/links/home                  # 反向代理装在哪台服务器上
GET    /api/watchers                    # 失联检查
POST   /api/watchers
POST   /api/watchers/{id}/test
DELETE /api/watchers/{id}
GET    /api/brief                       # 每日简报
PUT    /api/brief
POST   /api/brief/test
GET    /api/phone                       # App 的排列，随备份保存
PUT    /api/phone
GET    /api/backup                      # 备份
PUT    /api/backup
PUT    /api/backup/dav
DELETE /api/backup/dav
POST   /api/backup/run
GET    /api/backup/files
GET    /api/backup/export
POST   /api/backup/restore

GET    /api/push                        # 系统推送：公钥和已登记的手机
POST   /api/push/subscriptions
DELETE /api/push/subscriptions/{id}
POST   /api/push/subscriptions/{id}/test

GET    /api/system/network-settings
PUT    /api/system/network-settings
GET    /api/telegram/settings           # 把通知同时发到 Telegram
PUT    /api/telegram/settings
POST   /api/telegram/send

POST   /api/tg/bot<Token>/<方法>         # 兼容 Telegram，用来源自己的 Token
POST   /api/notify/<Token>              # Webhook，用来源自己的 Token
```

## 开发

```text
backend/app/
  api/            接口
  core/           配置、日志、加密
  db/             SQLite 读写
  services/
    outside.py    各个模块共用的部分：放行规则、登录、错误
    clawemail.py  每个模块一个文件：npm、substore、renewlet、komari、mailpit
    mail_watcher.py、*_watcher.py  新邮件监听
    hub.py        模块的添加、检查和转发
    alerts.py     节点的告警规则
    links.py      节点和续费、站点、脚本的关联
    sites.py      网址监测
    docker.py     容器管理
    openlist.py   网盘
    incidents.py  把同一次离线的提醒合成一条
    rules.py      自动处理
    assistant.py  AI 助手；model_client.py 连接模型，assistant_tools.py 和 assistant_ops.py 是它能查看和操作的，
                  assistant_facts.py 整理和遮盖内容，assistant_files.py 处理发来的文件
    watchdog.py   失联检查
    backup.py     备份和恢复
    notices.py    通知
    web_push.py   推送到手机
backend/agent/    装在各台机器上的容器小程序，和服务器用同一个镜像
android/          安卓 App
```

新增一种模块时，照着 `services/mailpit.py` 写一个文件，再登记到 `services/hub.py` 的 `CLIENTS`。

```bash
cd backend
pip install -r requirements-dev.txt
python app/main.py        # 需要先在根目录的 .env 里设置密码
python -m pytest
```

学AI，就来 [L 社区](https://linux.do)。
