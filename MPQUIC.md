# 可选 MPQUIC 实验构建

只在 `alpha` 变体并且明确传入 `-PwithMpquic=true` 时增加 `with_mpquic,with_mpbbr` 两个 Go 标签，启用专用工作区。不传参数、传 `false` 或构建 `meta` 时仍用原编译标签和原子模块，无需以下两个 fork。这里不改变配置、Auto 或健康检查。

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
fetch_mp mihomo 0f5ac198258701dc32a3fcb2b1c3d51b79c86b80
fetch_mp mp-quic-go 63aed685d5e36b8c6d80704e4249b84a12b539f3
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

## 配置

参见 `.mp-sources/mihomo/adapter/outbound/mpquic/README.md` 的**单内核**方式。实验版可在私有配置中声明 `type: mpquic`，无需本机 SOCKS 跳转；订阅中原有的 SOCKS5 测试节点不会被自动重写。将新节点只追加到原有手动选择组末尾，保留 Auto 和原先的默认项。双路径需指向同一实验服务端，指定的中转必须支持 UDP，不能经过原选择组造成回环。

CA、客户端证书、私钥以及可选口令/面板令牌文件必须保存到实验版应用自身的 `files/clash/` 私有目录，配置使用相对路径。不要向公共订阅、仓库、APK 或日志写入私钥、口令和令牌。切回 Auto 后，新连接沿用原路由，不承诺将历史连接跨协议迁移。
