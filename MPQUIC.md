# 可选 MPQUIC 实验构建

只在 `alpha` 变体并且明确传入 `-PwithMpquic=true` 时增加 `with_mpquic,with_mpbbr` 两个 Go 标签，启用专用工作区。不传参数、传 `false` 或构建 `meta` 时仍用原编译标签和原子模块，无需以下两个 fork。没有显式扩展的分组保持原有行为。

## 准备源码

在干净的本仓库根目录执行。保留上游子模块的固定版本（原 CMake 仍从该子模块读取版本，不能据此判断 MP 版本）。两个实验依赖单独检出，不执行 `git submodule update --remote`，不改默认 `go.mod`。以下示例使用干净 Linux 环境的公共 CA 包；不要嵌入私有 CA。

```sh
set -eu
git submodule update --init --recursive
mkdir -p .mp-sources
fetch_mp() {
    dir=".mp-sources/$1"
    git init -q "$dir"
    git -C "$dir" fetch --no-tags --depth=1 "https://github.com/tommyhuang6/$1.git" "$2"
    git -C "$dir" checkout -q --detach FETCH_HEAD
    test "$(git -C "$dir" rev-parse HEAD)" = "$2"
}
fetch_mp mihomo e6e3a6d54d866f356bdf1770ba9279c4632cd107
fetch_mp mp-quic-go 1a8c3a9800db2c38543e0834cdfb25502436f75b
cp /etc/ssl/certs/ca-certificates.crt .mp-sources/mihomo/component/ca/ca-certificates.crt
```

## 验证依赖与构建

使用本标签 `.github/workflows/build-release.yaml` 指定的 Go 1.26 工具链及 `.github/patch/` 补丁。在根目录可先验证 Android arm64 的依赖来源，无需修改全局 `GOWORK`：

```sh
(
    cd core/src/foss/golang
    export GOOS=android GOARCH=arm64 CGO_ENABLED=1
    GOWORK="$PWD/../../../mpquic.work" go list -deps -tags 'foss with_gvisor cmfa with_mpquic with_mpbbr' -f '{{.ImportPath}} {{.Dir}}' cfa/native |
        grep -E '/mpccbridge |/mpquic |github.com/qoke/mp-quic-go |mihomo/adapter/outbound '
)
```

上述四项都应来自 `.mp-sources/`。依赖检查不是 APK 编译。构建还需要 JDK 21、Android SDK 35、NDK 29.0.14206865 和兼容宿主架构的 CMake 等工具。使用独立检出，在不跟踪的 `local.properties` 中设置自有的 `custom.application.id=org.example.mpclash`，保留默认的 `.alpha` 后缀。使用自有签名，不提交密钥及签名配置。

```sh
./gradlew --no-daemon -PwithMpquic=true :app:assembleAlphaRelease
```

安装前核对 arm64-v8a APK 的包名、签名和原生库。独立包名不能让同一 Android 用户同时使用两个 VPN。

## 直接在 Auto 组中启用（推荐）

只在现有 `type: fallback` 组内添加 `x-mpquic` 字典，填入原生 MP 参数（不含 `name`、`type`）。例如 `fallback-group: Auto` 指向自身，`relay-group` 指向第二个成员即链式优选，`path-mode: fallback`。保留原先的两个成员和测速设置。把专用 UDP 隧道列表放在字典的 `tunnels` 字段内，监听仅限回环地址，使用相同服务端。删除独立 MPQUIC 选项、旧 SOCKS 转接节点和仅该转接使用的顶层隧道；不要删除实际的手动链式节点。

未启用 MP 的内核忽略该扩展。启用后的 Auto 通过私有会话处理 TCP 和 UDP，首次握手顺序参考 Auto 最近的检测结果。默认情况下，会话建立后优先健康的直连路径，即使中转完成了首次握手。直连失效时由 QUIC 选择已验证的备用路径，直连恢复后回切；未启用延迟阈值时，HTTP 204 的结果不改变已建立会话的主备角色。链式优选仍控制中转候选，沿用订阅的间隔、容差及手动选择。分组标签固定使用原名（例如 Auto），卡片沿用普通分组的选中项样式；健康检查选中项不代表已验证的传输路径。重复点选同一 Auto 不关闭现有连接。

预先配置匹配的服务端和私有证书文件；缺少凭据时原生加载会失败。要恢复普通 Auto，删除该组的 `x-mpquic` 并重新加载，或使用不支持该功能的原版内核。手动选择独立代理不等于在同一会话里迁移。

### 可选：上层选择组共享会话

在 Auto 的同一个 `x-mpquic` 字典内添加 `selector-group: Oracle`（填写包含 Auto 的 select 组名）。选择 Auto 恢复自动选路（默认直连优先），点直连优先用直连，点链式优选跟随其结果，点具体候选则优先验证对应路径。还可用 `manual-tunnels` 增加一条仅手选的路径，格式同 `tunnels`，其代理必须是该选择组支持 UDP 的单节点，目标必须是同一 MP 服务。原有的自动候选列表不变。省略这两个键即恢复仅 Auto 使用私有会话的方式。

手动选择链式优选时，若测速第一名尚未通过路径验证，先用同组已验证且可用的中转，待第一名验证通过后再切换。点选具体节点不做这种替代；冷启动时若没有可用中转，仍需等待路径验证。

在已映射成员间切换不会按组关闭现有连接；新路径验证失败时保留可用路径，选中项不一定是当前实际路径。代理页标题下方的 MPQUIC 路径来自已验证会话，横线表示当前无可报告的路径；卡片仍高亮用户的选择。其他分组、未映射的独立节点和普通内核保持原有切换方式。已有普通协议连接、应用重启和配置重载不属于会话迁移。

### 可选：Auto 按直连二测延迟切换

在 Auto 的 `x-mpquic` 中配置 `direct-delay-threshold: 300`，并在配置顶层开启 `unified-delay: true`。只使用直连节点对 Auto 测速地址成功复用连接的第二次请求延迟。高于 300ms 时优先使用已验证的自动中转，低于 300ms 时优先直连。等于阈值或测速失败不改变原偏好；切网后旧样本失效。Auto 显示当前传输分支，手动指定的路径不受阈值影响。

复用现有手动和定时测速，不增加探测频率，也不修改 QUIC 原生故障检测。延迟在阈值上下波动可能引起反复切换。删除该键或设为 0 后重载即可恢复默认策略。

## 统一延迟与健康检查

切页、手动测速完成后和代理页面在前台时（每两秒）刷新当前页面及引用的自动组，只读取已有结果，不触发额外探测。使用相同测试地址时，URLTest 卡片显示当前选中成员的延迟，失败或没有结果时留空。Auto 作为独立的 MPQUIC 会话保留自身的实测值，不用直连或链式成员的延迟代替。

Alpha 使用此工作区时，在「设置 → Meta 特性 → 统一延迟」选择「不修改」可继承订阅。仅在 `unified-delay: true` 时，首个 HEAD 连同建连用于预热，复用同一连接的第二个 HEAD 才计入延迟。不能复用、第二次失败或未命中配置的预期状态码，均判本次测速失败，不回填首测。关闭时保持原先的单次请求。

分组自动和手动健康检查的预热上限为 `max(6000ms, timeout)`，第二次单独使用原 `timeout`。冷启动失败可能需要更久才能判定。调用方主动取消或设置更短的总截止时间仍有效。此项不修改 MPQUIC 的路径故障判断。

确认没有可用的物理网络时，暂停绑定组的主动探路和关联测速，避免因本机离线轮询中转。切换网络后丢弃旧网络未完成的测速结果，重新验证路径并刷新活跃组的健康检查。网络变化由 Android 异步通知，不能撤销通知前已入库的样本；长时间断网仍可能超过 QUIC 或应用自身的超时。

## 独立节点配置（可选替代方案）

参见 `.mp-sources/mihomo/adapter/outbound/mpquic/README.md` 的**单内核**方式。实验版可在私有配置中声明 `type: mpquic`，无需本机 SOCKS 跳转；没有显式扩展的 SOCKS5 节点不变。将新节点只追加到原有手动选择组末尾，保留 Auto 和原先的默认项。双路径需指向同一实验服务端，指定的中转必须支持 UDP，不能经过原选择组造成回环。

CA、客户端证书、私钥以及可选口令/面板令牌文件必须保存到实验版应用自身的 `files/clash/` 私有目录，配置使用相对路径。不要向公共订阅、仓库、APK 或日志写入私钥、口令和令牌。切回 Auto 后，新连接沿用原路由，不承诺将历史连接跨协议迁移。

## 兼容旧版 SOCKS 入口（仅独立节点方案）

保留一个顶层、指向回环地址的 SOCKS5 节点，并在该节点内加入 `x-mpquic` 字典。字典只放原生节点的参数（去掉 `name` 和 `type`），不要把凭据内容写入订阅。在新版私有目录预置所需证书、私钥和口令文件后才可加载含扩展的配置。没有原生支持的版本仍解析为 SOCKS5。MP 构建在解析时替换为同名原生节点，不合并外层 SOCKS 账号或拨号设置；扩展无效会拒绝加载，不静默回退。

专用的 `tunnels` 可以嵌在扩展内，供新版单独加载；它只接受与路径一一对应的回环 UDP 监听，并须指向同一服务端 IP 和端口。与旧版顶层隧道错开监听端口。隧道在配置加载时注册，只有选择该节点并产生流量时才使用统一会话。Auto 保持首位，不要把该节点加入 Auto 或测速组。单独使用原生节点的方式也仍然可用。

## 主备与底层网络切换（可选）

若要复用原有选择结果，只在同一内核中显式声明的 MP 节点上添加以下字段，不要把 MP 节点放进 Auto 或测速组：

```yaml
    path-mode: fallback
    fallback-group: Auto
    relay-group: Oracle链式优选
```

Auto 应为按「单个直连节点、上述 url-test 组」排序的 fallback 组。保留原来的默认选择和健康检查。用 `candidate-names` 精确列出链式成员的原名，顺序与 `candidates` 的本机 UDP 端口一一对应，而非按界面排序。MP 读取已有分组结果，只有验证通过的路径才能接管；失效时传输层可先行抢修。启用该联动且至少两个中转时，客户端空闲保活请求间隔为 1 秒，会增加少量空闲流量。两项组名都省略则不联动。旧版 SOCKS 测试进程不能直接读取原 APK 内部的分组状态。

仅在实验客户端的 `type: mpquic` 节点中添加 `path-mode: fallback`。直连可用时优先直连，已验证的中转留作备用；省略此项仍维持原先的聚合模式。Mihomo 自带的 `type: fallback` 代理组不变，不会迁移既有普通连接。

推荐在独立的 MP 服务端启用 `-handover`，预留快速连续换网所需的路径编号。仅启用 MP 的 Alpha 构建监听底层网络变化，不请求启用蜂窝数据，不绑定全局网络，不重建 VPN。更换网络或源地址时会合并短时间内的重复通知，切换期间旧地址未经新网络验证不抢占已可用的新路径；主路验证未及时完成时，约 140 毫秒后也开始验证另一条路径。系统只报告 VPN 时，候选网络变化仅为提示，仍须由 QUIC 对新路径进行验证。备用路径不是第二张物理网卡，也不保证移动网络同时可用。

启用主备保护并有已验证的主备路径时，无确认故障计时取平滑 RTT 的三倍，限于 500～800ms。独立的 900ms 数据保护在同一路径重传及拆帧时保留原始发送时间，换路后重新计时。有健康备路时两类故障均要求及时的探针确认才恢复。上述数值不是业务交付的硬上限，不改变 Auto 的 HTTP 测速规则。

验收应在相同会话和流上核对数据完整性、服务器观察到的地址变化和恢复用时，并测试不可用的新网络不会主动撤掉工作路径。命令行手动注入换网事件的测试不能替代 Android 系统自动回调测试。长时间断网、应用退出或上游会话失效仍可能中断业务。
