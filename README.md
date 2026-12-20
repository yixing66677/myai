# MyAI（com.example.myai）

Android 上的本地/云端混合 AI 客户端：多模型会话、工具调用、内置 llama.cpp 推理、离线 OCR、数学引擎、文档渲染等。

## 版本与包名

| 类型 | 包名 | 说明 |
|---|---|---|
| 测试版（debug） | `com.example.myai` | 直接 `assembleDebug` 安装 |
| 正式版（release） | `com.example.myai.release` | R8 混淆 + 资源压缩，可与测试版并存 |

两者当前都用 debug 证书签名，方便装机验证；上架前需换成正式 keystore。

## 构建

```powershell
# 测试版
.\gradlew.bat assembleDebug

# 正式版（R8 full mode）
.\gradlew.bat assembleRelease
```

产物：
- 测试版 `app/build/outputs/apk/debug/app-debug.apk`
- 正式版 `app/build/outputs/apk/release/app-release.apk`
- 混淆映射 `app/build/outputs/mapping/release/mapping.txt`（崩溃堆栈回追用）

环境：JDK 11+，Android SDK compileSdk 37，NDK 30.0.16248370（仅打包已编译的 native 二进制时不需要 NDK 编译）。

## 混淆（R8）

`release` 开启 `optimization { enable = true }`（裁剪 + 混淆 + 优化 + 资源压缩），keep 规则集中在
`app/src/main/keepRules/rules.keep`，AGP 自动合并。已覆盖：

- PDFBox / FontBox（反射加载字体与滤镜）
- ML Kit 离线 OCR、条码识别
- ONNX Runtime、JLaTeXMath、EdgeVDB（JNI + 反射）
- Symja 数学引擎及其传递依赖（apfloat / Kryo / log4j2 / jgrapht / choco / logicng）
- WebView `@JavascriptInterface` 方法名
- Android 上不存在的 JVM 管理/OSGi 类统一 `-dontwarn`

> 注意：`optimization.enable = true` 的 AGP 版本对缺失类默认报错（不再只是警告），
> 新增依赖若引用 JVM-only 类，需要补 `-dontwarn`，否则 `assembleRelease` 会直接失败。

## 目录

- `app/src/main/java/com/example/myai` —— 源码（`net/` 是各家 API 适配与思考参数逻辑，`ui/` 页面，`data/` 存储）
- `app/src/main/assets` —— 文档渲染前端、离线 OCR/向量模型等
- `app/src/main/jniLibs` —— 预编译 native 二进制（`libllamaserver.so` 实为 llama-server 可执行文件）
- `tools/` —— 辅助脚本

`third_party/`（vendored llama.cpp 源码树）与 `dsh-Go-*` 体积过大，未入库，需要时自行 clone。

## 许可与第三方

本项目为个人项目。内置/依赖的第三方组件各自遵循其原始许可（llama.cpp MIT、PDFBox-Android Apache-2.0、
Symja LGPL-3.0、libadb-android Apache-2.0 等），分发时请保留相应声明。
