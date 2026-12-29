# @name@

使用本地 KoTandem SDK 和 JDK 17+ 构建。换机器时设置环境变量 KOTANDEM_HOME 指向 SDK 源码根目录。
在 Apple Silicon macOS 或 Linux x64/arm64 运行 ./build.sh，使用输出的两个可执行文件路径。
在同一个终端中执行以下命令，将 TARGET 替换为构建输出中的目标名。

    export KOTANDEM_TOKEN="$(openssl rand -hex 32)"
    server/build/bin/TARGET/debugExecutable/server.kexe &
    pid=$!
    # 等待 server.ready 后执行
    client/build/bin/TARGET/debugExecutable/client.kexe
    kill "$pid"
    unset KOTANDEM_TOKEN

预期输出为 Hello, KoTandem! 共享接口在 contract，业务实现在 server，代理调用在 client。
修改接口后重新构建即可。演示令牌只用于本机验证，部署前需接入真实身份服务。

在项目根目录运行。服务端读取 config/application.yaml，客户端只读取 config/client.yaml。
可添加 application-development.yaml 以及不提交到版本库的 application-local.yaml。
服务端支持 --config 指定路径和 --check-config 预检，客户端可通过 KOTANDEM_CLIENT_CONFIG 指定文件。
演示令牌通过 KOTANDEM_TOKEN 提供。修改端口时同时更新客户端配置。

Native 服务端默认使用 CIO。可在 gradle.properties 设置 koRuntime=standard 或 performance，
同时设置 koRuntimeBundle 和 koRuntimeSha256。使用本地 SDK 的 docs/guide/reference.md 中
“新工程的原生服务端运行库”一节核对平台、版本和摘要。客户端不链接服务端运行库。
