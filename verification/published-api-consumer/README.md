# KOOM 发布依赖消费者验证

此项目独立解析 Maven 发布产物，不引用 KOOM 源码模块，也不从 Maven Local 获取个人坐标。Kotlin 编译器使用 1.9.25，Gradle Wrapper 复用主仓库的 7.2。

六个 Debug 变体覆盖 Java、Native、Thread 监控库的 SharedCpp 和 StaticCpp 坐标。每个变体只声明一个监控库，通过 API 探针编译基础父类、配置 Builder 接口和 Lifecycle 类型。探针只验证编译和打包，不执行监控逻辑，不代表设备运行验收。

在 KOOM 仓库根目录执行，并通过 `ANDROID_HOME` 指定已安装 Android SDK：

```sh
# 发布前：使用本次签名产物所在的独立 Maven 仓库。
bash ./gradlew -p verification/published-api-consumer \
  -Pkoom.version=2.2.4 -Pkoom.repo="$PWD/build/central-staging" \
  :app:assembleDebug --console=plain

# 发布后：默认仅从公开 Central 获取个人坐标。
bash ./gradlew -p verification/published-api-consumer \
  -Pkoom.version=2.2.4 :app:assembleDebug --refresh-dependencies --console=plain
```

如需重新验证旧版本能被此探针检出，执行以下命令；预期编译失败，报告基础父类与 Lifecycle 类型缺失：

```sh
bash ./gradlew -p verification/published-api-consumer \
  -Pkoom.version=2.2.3 :app:compileJavaSharedDebugKotlin --console=plain
```

JDK 使用当前项目已验证的 JBR 17。与常规构建一样，主仓库生成发布产物成功不能替代独立消费者验收。
