#!/bin/bash
# 手动构建 Momo Helper APK（不用 Gradle——本机 Gradle daemon 无法通信，见 docs/build-notes.md）。
# 工具链：aapt2（资源+打包）→ kotlinc（Kotlin+Java 编译）→ d8（dex）→ 加 Paho 非 class 资源 → zipalign → apksigner。
# 用法：bash ~/workspace/momo-helper/app/build.sh
set -e
VERSION_CODE=55
VERSION_NAME="1.0.55"
APP="$(cd "$(dirname "$0")" && pwd)"

echo "== 0. 版本一致性检查 =="
# 心跳里的 app_version 是手写字符串，1.0.4 就漏改成了 1.0.3（服务器上版本号一直错）。
# 构建前强制检查：BridgeService.kt 里的 app_version 必须和 versionName 一致，否则停住。
if ! grep -q "put(\"app_version\", \"$VERSION_NAME\")" "$APP/app/src/main/java/com/liu/momohelper/BridgeService.kt"; then
  echo "版本不一致：BridgeService.kt 里的 app_version 不是 $VERSION_NAME，停住"
  exit 1
fi
# JDK：优先用 workspace 里自带的 Temurin（虚拟机换机后系统 apt 装的 JDK 会丢，
# 2026-11-06 换机后 /usr/lib/jvm 就没了，构建直接报 java: command not found），
# 没有再回落到系统路径。
if [ -d "$HOME/workspace/momo-helper/tools/jdk-17.0.21+9" ]; then
  export JAVA_HOME="$HOME/workspace/momo-helper/tools/jdk-17.0.21+9"
elif [ -d /usr/lib/jvm/java-17-openjdk-amd64 ]; then
  export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
fi
export PATH="$JAVA_HOME/bin:$PATH"
TOOLS="$HOME/workspace/momo-helper/tools"
SDK="$TOOLS/android-sdk"
BT="$SDK/build-tools/34.0.0"
ANDROID_JAR="$SDK/platforms/android-34/android.jar"
KOTLINC="$TOOLS/kotlinc/bin/kotlinc"
STDLIB="$TOOLS/kotlinc/lib/kotlin-stdlib.jar"
PAHO="$TOOLS/paho-mqttv3-1.2.5.jar"
BUILD="$APP/build-manual"
rm -rf "$BUILD"
mkdir -p "$BUILD/gen" "$BUILD/classes" "$BUILD/dex"

echo "== 0b. ML Kit OCR (1.0.45 read_chat, replaces Tesseract) =="
# Tesseract（tess-two 9.1.0）在安卓上又慢（8-12 秒一张）又爱卡住，90 秒超时
# 都回不来，read_chat 一直修不好。1.0.45 起换成 Google ML Kit Text
# Recognition v2 中文 bundled 模型：1.5-2 秒一张、约 95% 准、稳定。
# AAR 来自 Google Maven，存 tools/mlkit/（2026-11-20 下载）：
#   text-recognition-chinese 16.0.1：bundled 中文模型（assets 里）
#   text-recognition 16.0.1：bundled 拉丁模型（assets 里）+ 拉丁 ModuleDescriptor
#     ——1.0.47 新增：中文识别器是“中文+拉丁”（config label 是
#     taser_tflite_gocrchinese_and_latin_...），引擎文件（taser_tflite_gocrlatin_*
#     共 5 个）在拉丁 AAR 里；1.0.45 只打了中文模型，缺这 5 个引擎文件和拉丁
#     ModuleDescriptor。重叠的 16 个 assets 经 cmp 验证内容完全相同，拷贝
#     顺序不影响结果。另见 docs/parse-1.0.47.md。
#   play-services-mlkit-text-recognition-chinese 16.0.1：ChineseTextRecognizerOptions
#   play-services-mlkit-text-recognition-common 19.1.0：TextRecognition/TextRecognizer
#   text-recognition-bundled-common 17.0.0：bundled 引擎 + pipeline .so
#   common 18.11.0（MlKitContext）、vision-common 17.3.0（InputImage）、
#   vision-interfaces 16.3.0（Detector）、play-services-tasks 18.2.0（Task）、
#   play-services-basement 18.4.0、play-services-base 18.5.0、
#   transport-api/backend-cct/runtime（telemetry）、firebase-components /
#   firebase-encoders（jar）/ firebase-encoders-json、javax.inject（jar，
#   1.0.48：transport-runtime 的 Dagger Factory 链必需，见下）、odml image、
#   androidx.core core 1.13.1（ContextCompat 等；1.0.49：core 1.2.0 太老，
#   缺 MenuHost/MenuProvider/BundleCompat/多窗口 Provider 等新类，activity
#   1.9.3 / fragment 1.8.5 引用它们，见 docs/parse-1.0.49.md）。
#   1.0.49 一次性补齐闭包（此前 1.0.47/1.0.48 的 dex 核对漏了 14 个未定义
#   类型，ArraySet 在真机上又报出来；这次把 dex 引用闭包算到底）：
#   fragment 1.8.5、activity 1.9.3、savedstate 1.2.1、tracing 1.0.0、
#   arch core-runtime 2.2.0、exifinterface 1.3.7、versionedparcelable 1.2.0、
#   lifecycle-runtime 2.6.2、lifecycle-viewmodel 2.6.2、
#   lifecycle-livedata-core 2.6.2、lifecycle-viewmodel-savedstate 2.6.2、
#   loader 1.1.0、viewpager 1.0.0、core-ktx 1.13.1、customview 1.2.0、
#   interpolator 1.0.0（以上 AAR）；collection 1.2.0、lifecycle-common 2.6.2、
#   arch core-common 2.2.0、concurrent-futures 1.2.0、listenablefuture 1.0、
#   kotlinx-coroutines-core-jvm 1.8.1、atomicfu-jvm 0.23.2（以上 jar）。
#   注意版本陷阱：2024 年后 AndroidX/Kotlin 库陆续改 KMP 发布——collection
#   1.3.0+/lifecycle 2.8.x/coroutines-core 1.8.x/atomicfu 的 plain jar 只是
#   KMP 元数据（.knm，无 .class），真类在 -jvm 版或老版本里；collection
#   1.7.0/lifecycle-common 2.8.7 的 AAR 是 404（它们根本不是 AAR 包装）。
#   本次用的都是经 unzip -l 验过含真 .class 的版本，见 parse-1.0.49.md。
#   lifecycle 桩已删（1.0.49）：lifecycle-common 2.6.2 的真 jar 到手后，
#   源码里 Lifecycle/LifecycleObserver/OnLifecycleEvent 三个桩会和真类重名
#   导致 d8 duplicate class，桩已移走（备份在 /tmp/lifecycle-stubs-backup/）。
# 只打包 arm64-v8a（liu 的手机是 Galaxy S21+）。注意两处和 Tesseract 一样：
# .so 必须用 zip -0 不压缩存放（targetSdk 34 下 extractNativeLibs 默认 false）；
# 模型 assets 也用 zip -0（.tflite 要 mmap，压缩过打不开）。
# androidx.annotation 的 AAR 在 Google Maven 上 404、Maven Central
# 不通，所以像 1.0.44 的 Shizuku 桩一样在源码里放最小桩
# （app/src/main/java/androidx/annotation/）。
MLKIT_DIR="$TOOLS/mlkit"
MLKIT_BUILD="$BUILD/mlkit"
mkdir -p "$MLKIT_BUILD"
MLKIT_JARS=""
MLKIT_CP=""
for aar in \
  text-recognition-chinese-16.0.1 \
  text-recognition-16.0.1 \
  play-services-mlkit-text-recognition-chinese-16.0.1 \
  play-services-mlkit-text-recognition-common-19.1.0 \
  text-recognition-bundled-common-17.0.0 \
  common-18.11.0 \
  vision-common-17.3.0 \
  vision-interfaces-16.3.0 \
  play-services-tasks-18.2.0 \
  play-services-basement-18.4.0 \
  play-services-base-18.5.0 \
  transport-api-2.2.1 \
  transport-backend-cct-2.3.3 \
  transport-runtime-2.2.6 \
  firebase-components-16.1.0 \
  firebase-encoders-json-17.1.0 \
  image-1.0.0-beta1 \
  core-1.13.1 \
  core-ktx-1.13.1 \
  fragment-1.8.5 \
  activity-1.9.3 \
  lifecycle-runtime-2.6.2 \
  lifecycle-viewmodel-2.6.2 \
  lifecycle-livedata-core-2.6.2 \
  lifecycle-viewmodel-savedstate-2.6.2 \
  savedstate-1.2.1 \
  tracing-1.0.0 \
  core-runtime-2.2.0 \
  exifinterface-1.3.7 \
  versionedparcelable-1.2.0 \
  loader-1.1.0 \
  viewpager-1.0.0 \
  customview-1.2.0 \
  interpolator-1.0.0 ; do
  mkdir -p "$MLKIT_BUILD/$aar"
  unzip -o -q "$MLKIT_DIR/$aar.aar" 'classes.jar' -d "$MLKIT_BUILD/$aar"
  MLKIT_JARS="$MLKIT_JARS $MLKIT_BUILD/$aar/classes.jar"
  MLKIT_CP="$MLKIT_CP:$MLKIT_BUILD/$aar/classes.jar"
done
# d8 8.2.2（build-tools 34.0.0）构建坑（1.0.49）：桥接方法上的
# MethodParameters 属性如果含未命名参数（name_index=0，javac 对合成桥接
# 方法会这样发），d8 直接抛 NPE（String.length() on null），整个构建挂掉。
# 触发的 AAR：customview 1.2.0（6 个类）、fragment 1.8.5（49 个类）。
# 构建时把这类坏属性删掉（app/strip_bad_method_params.py，只删含
# name_index=0 的属性；该属性只影响反射取参数名，运行无影响）。
# 注意：必须在解包后、d8 前处理；AAR 本体不动，每次构建都重跑。
echo "== strip bad MethodParameters (d8 8.2.2 NPE workaround) =="
python3 "$APP/strip_bad_method_params.py" "$MLKIT_BUILD"/*/classes.jar
# firebase-encoders 只有 jar（没有 AAR）。
MLKIT_JARS="$MLKIT_JARS $MLKIT_DIR/firebase-encoders-16.1.0.jar"
MLKIT_CP="$MLKIT_CP:$MLKIT_DIR/firebase-encoders-16.1.0.jar"
# javax.inject 只有 jar（没有 AAR）。1.0.48 新增：transport-runtime-2.2.6 的
# POM 声明依赖 javax.inject:javax.inject:1，但 1.0.45–1.0.47 都没打它。
# 真机 1.0.47 报 ocr_init_failed: NoClassDefFoundError: ...datatransport/
# runtime/dagger/internal/Factory——Factory extends javax.inject.Provider，
# dex 里有 Factory、没有 Provider，ART 链接 Factory 时因超接口缺失而失败。
# 这个 jar 只有 6 个类（Provider/Inject/Singleton/Named/Qualifier/Scope），
# SHA1 已验 6975da39a7040257bd51d21a231b76c915872d38（Maven Central）。
MLKIT_JARS="$MLKIT_JARS $MLKIT_DIR/javax.inject-1.jar"
MLKIT_CP="$MLKIT_CP:$MLKIT_DIR/javax.inject-1.jar"
# 1.0.49 新增的 jar（没有 AAR，见 0b 说明；闭包核对见 docs/parse-1.0.49.md）：
#   collection-1.2.0：ArrayMap/ArraySet/LruCache/SimpleArrayMap（1.3.0+ 是 KMP
#     元数据包，无 .class；1.2.0 才有真类）。
#   lifecycle-common-2.6.2：Lifecycle/LifecycleOwner/LifecycleObserver/
#     LifecycleRegistry 的基类等（2.8.x 是 KMP 元数据包）。
#   core-common-2.2.0：arch SafeIterableMap/FastSafeIterableMap/Function。
#   concurrent-futures-1.2.0：ResolvableFuture（core 1.13.1 引用它）。
#   listenablefuture-1.0：Guava ListenableFuture（concurrent-futures 依赖它）。
#   kotlinx-coroutines-core-jvm-1.8.1 + atomicfu-jvm-0.23.2：activity 1.9.3
#     的 PipHintTrackerKt/ContextAwareKt 引用 coroutines（plain 版是 KMP
#     元数据包，必须用 -jvm 版）。
for j in \
  collection-1.2.0.jar \
  lifecycle-common-2.6.2.jar \
  core-common-2.2.0.jar \
  concurrent-futures-1.2.0.jar \
  listenablefuture-1.0.jar \
  kotlinx-coroutines-core-jvm-1.8.1.jar \
  atomicfu-jvm-0.23.2.jar ; do
  # concurrent-futures-1.2.0.jar 里也有 2 个带坏 MethodParameters 的类
  # （CallbackToFutureAdapter$SafeFuture$1、DirectExecutor），和 AAR 一样
  # 构建时拷一份、打补丁再用（jar 本体不动）。
  if [ "$j" = "concurrent-futures-1.2.0.jar" ]; then
    mkdir -p "$BUILD/mlkit-stripped"
    cp "$MLKIT_DIR/$j" "$BUILD/mlkit-stripped/$j"
    python3 "$APP/strip_bad_method_params.py" "$BUILD/mlkit-stripped/$j"
    MLKIT_JARS="$MLKIT_JARS $BUILD/mlkit-stripped/$j"
    MLKIT_CP="$MLKIT_CP:$BUILD/mlkit-stripped/$j"
  else
    MLKIT_JARS="$MLKIT_JARS $MLKIT_DIR/$j"
    MLKIT_CP="$MLKIT_CP:$MLKIT_DIR/$j"
  fi
done
ls -la $MLKIT_BUILD/*/classes.jar | head -20
# arm64 pipeline .so + 中文模型 assets（后者在 6b 步打进 APK）。
mkdir -p "$MLKIT_BUILD/lib/arm64-v8a"
unzip -o -q "$MLKIT_DIR/text-recognition-bundled-common-17.0.0.aar" 'jni/arm64-v8a/*.so' -d "$MLKIT_BUILD/jni-tmp"
cp "$MLKIT_BUILD/jni-tmp/jni/arm64-v8a/"*.so "$MLKIT_BUILD/lib/arm64-v8a/"
mkdir -p "$MLKIT_BUILD/assets"
unzip -o -q "$MLKIT_DIR/text-recognition-chinese-16.0.1.aar" 'assets/*' -d "$MLKIT_BUILD/assets-tmp"
cp -rf "$MLKIT_BUILD/assets-tmp/assets/"* "$MLKIT_BUILD/assets/"
# 1.0.47：再加 bundled 拉丁模型的 assets（见 0b 说明；重叠文件内容相同）。
# 注意 -f：AAR 解出来的文件是只读的，不加 -f 第二次 cp 覆盖同名文件会报
# Permission denied 而构建中断（set -e）。
unzip -o -q "$MLKIT_DIR/text-recognition-16.0.1.aar" 'assets/*' -d "$MLKIT_BUILD/assets-lat-tmp"
cp -rf "$MLKIT_BUILD/assets-lat-tmp/assets/"* "$MLKIT_BUILD/assets/"
ls -la "$MLKIT_BUILD/lib/arm64-v8a/"
find "$MLKIT_BUILD/assets" -type f | head -5
find "$MLKIT_BUILD/assets" -type f | wc -l

echo "== 0c. Shizuku (1.0.42 自动解锁) =="
# Shizuku API + Provider AAR（dev.rikka.shizuku:api/provider:13.1.5，Maven Central 下的，
# 存在 tools/shizuku/）：classes.jar 进 kotlinc/d8。没有 Gradle，AAR 不含资源，
# 只有 classes.jar + manifest（manifest 里声明的东西已手写进本工程的 AndroidManifest）。
# 注意：androidx.annotation 拿不到（Maven Central 404、Google Maven 被墙），
# 本工程自己的代码不用 androidx.annotation（不用 @Keep，本工程不跑 R8）；
# 但 Shizuku API 类文件引用了 androidx.annotation.NonNull/Nullable/RestrictTo。
# 1.0.44 起在源码里放了这三个注解的最小桩（app/src/main/java/androidx/annotation/，
# 仅 CLASS 保留期的标记注解），让 dex 自带它们。
# 更关键的坑（1.0.44 根因）：api-13.1.5.aar 的 classes.jar 里根本没有
# moe.shizuku.server.*（IShizukuService 等 AIDL 接口）——它们在 Shizuku-API
# 仓库的独立 aidl 模块里，Gradle 构建时才一起编进来。手动构建只加了 api +
# provider 两个 AAR，缺了这 4 个类，Shizuku 在真机上加载/校验失败，
# status 报 "error: rikka.shizuku.Shizuku"。1.0.44 起把这 4 个 .aidl 文件
# 放进 app/src/main/aidl/moe/shizuku/server/（0d 步一起编）。
SHIZUKU_DIR="$TOOLS/shizuku"
SHIZUKU_BUILD="$BUILD/shizuku"
mkdir -p "$SHIZUKU_BUILD"
unzip -o -q "$SHIZUKU_DIR/api-13.1.5.aar" 'classes.jar' -d "$SHIZUKU_BUILD/api"
unzip -o -q "$SHIZUKU_DIR/provider-13.1.5.aar" 'classes.jar' -d "$SHIZUKU_BUILD/provider"
SHIZUKU_API_JAR="$SHIZUKU_BUILD/api/classes.jar"
SHIZUKU_PROV_JAR="$SHIZUKU_BUILD/provider/classes.jar"
ls -la "$SHIZUKU_API_JAR" "$SHIZUKU_PROV_JAR"

echo "== 0d. aidl (1.0.42 IUnlockService; 1.0.44 moe.shizuku.server) =="
# aidl 生成 IUnlockService.java（Stub + asInterface），kotlinc 再和 Kotlin 源码一起编。
# 接口只用 String/String[]，不用 import 框架 aidl 文件。
# 1.0.44：同时编 moe.shizuku.server.*（IShizukuService 等 4 个接口，Shizuku API
# 的字段/方法类型依赖它们；只在 aidl 模块里有，不在 api AAR 里，缺了它们
# Shizuku 类在真机上加载失败）。IShizukuService.aidl import 另外三个，
# -I 指到 aidl 根目录即可解析。注意：本机 build-tools 34 的 aidl 一次只
# 接受一个输入文件，逐个调。
mkdir -p "$BUILD/gen-aidl"
for f in \
  "$APP/app/src/main/aidl/com/liu/momohelper/IUnlockService.aidl" \
  "$APP/app/src/main/aidl/moe/shizuku/server/IShizukuService.aidl" \
  "$APP/app/src/main/aidl/moe/shizuku/server/IShizukuApplication.aidl" \
  "$APP/app/src/main/aidl/moe/shizuku/server/IShizukuServiceConnection.aidl" \
  "$APP/app/src/main/aidl/moe/shizuku/server/IRemoteProcess.aidl"; do
  # -p 框架预编译 aidl：IShizukuService 用了 Bundle/Intent 等框架类型，
  # 不加 -p 会报 "Couldn't find import for class Bundle"。
  "$BT/aidl" -p "$SDK/platforms/android-34/framework.aidl" \
    -I"$APP/app/src/main/aidl" -o "$BUILD/gen-aidl" "$f"
done
find "$BUILD/gen-aidl" -name "*.java" | head

echo "== 1. aapt2 compile resources =="
"$BT/aapt2" compile --dir "$APP/app/src/main/res" -o "$BUILD/compiled-res.zip"

echo "== 2. aapt2 link (apk without dex, generates R.java) =="
"$BT/aapt2" link -o "$BUILD/app-unsigned.apk" \
  --manifest "$APP/app/src/main/AndroidManifest.xml" \
  -I "$ANDROID_JAR" \
  --java "$BUILD/gen" \
  --min-sdk-version 26 --target-sdk-version 34 \
  --version-code $VERSION_CODE --version-name $VERSION_NAME \
  --auto-add-overlay \
  -A "$APP/app/src/main/assets" \
  "$BUILD/compiled-res.zip"

echo "== 3. kotlinc (sources + R.java + aidl -> classes) =="
# 注意：kotlinc 传 .java 文件只做符号解析。1.0.44 实测：kotlinc 1.9.24 默认
# 用 K2 编译器，它对 .java 文件只解析、不生成 .class——R.java / aidl 生成的
# Java / 注解桩都不会进 dex。R 的字段是编译期常量、被内联进 Kotlin 字节码，
# 所以 App 照跑；但 IUnlockService、moe.shizuku.server.* 是接口，运行时
# 加载不到就报 NoClassDefFoundError（1.0.42/1.0.43 的解锁服务其实一直缺
# IUnlockService）。所以 .java 文件必须再过一遍 javac（见 3b 步）。
"$KOTLINC" -J-Xmx768m \
  -jvm-target 1.8 \
  -cp "$ANDROID_JAR:$STDLIB:$PAHO$MLKIT_CP:$SHIZUKU_API_JAR:$SHIZUKU_PROV_JAR" \
  -d "$BUILD/classes" \
  "$APP/app/src/main/java/com/liu/momohelper/"*.kt \
  "$APP/app/src/main/java/androidx/annotation/"*.java \
  "$BUILD/gen/com/liu/momohelper/R.java" \
  $(find "$BUILD/gen-aidl" -name "*.java")

echo "== 3b. javac (Java sources -> classes) =="
# 把 kotlinc 只解析不生成的 .java 文件真正编成 .class：R.java、aidl 生成的
# Java（IUnlockService + moe.shizuku.server.*）、androidx.annotation 桩。
# （1.0.49 起不再编 androidx/lifecycle 桩：真 lifecycle-common jar 已到手，
# 桩和真类重名会导致 d8 duplicate class，见 0b 说明。）
# 用 JDK 17 的 javac，目标字节码 1.8，和 kotlinc 一致。classpath 里加
# $BUILD/classes（kotlinc 刚编好的 Kotlin 类），以防 Java 代码引用它们。
"$JAVA_HOME/bin/javac" -nowarn -encoding UTF-8 -source 8 -target 8 \
  -cp "$ANDROID_JAR:$STDLIB:$PAHO$MLKIT_CP:$SHIZUKU_API_JAR:$SHIZUKU_PROV_JAR:$BUILD/classes" \
  -d "$BUILD/classes" \
  "$APP/app/src/main/java/androidx/annotation/"*.java \
  "$BUILD/gen/com/liu/momohelper/R.java" \
  $(find "$BUILD/gen-aidl" -name "*.java")
echo "javac 产物："
find "$BUILD/classes" -name "*.class" | grep -iE "moe/shizuku/server|androidx/annotation|IUnlockService|/R\.class|R\\$" | head -20

echo "== 4. d8 (classes -> dex) =="
cd "$BUILD/classes" && jar cf "$BUILD/classes.jar" . && cd "$APP"
"$BT/d8" --lib "$ANDROID_JAR" --min-api 26 --release \
  --output "$BUILD/dex" \
  "$BUILD/classes.jar" "$STDLIB" "$PAHO" $MLKIT_JARS "$SHIZUKU_API_JAR" "$SHIZUKU_PROV_JAR"

echo "== 5. add dex to apk =="
cd "$BUILD/dex"
zip -q -r "$BUILD/app-unsigned.apk" classes*.dex
cd "$APP"

echo "== 6. add Paho non-class resources to apk =="
# Paho 运行时用 ResourceBundle 读 org/.../nls/logcat.properties 等资源文件，
# 还用 ServiceLoader 读 META-INF/services/...NetworkModuleFactory。
# d8 只处理 .class，资源必须原样打进 APK，否则 connect() 抛 MissingResourceException
# （2026-11-06 用户真机实测：Can't find bundle ... nls.logcat, locale zh_CN_#Hans）。
# 排除 .class 和 jar 自身的签名文件（MANIFEST.MF/.SF/.RSA，签名由 apksigner 重新生成）。
mkdir -p "$BUILD/paho-res"
python3 - "$PAHO" "$BUILD/paho-res" <<'PYEOF'
import sys, zipfile
src, dst = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(src) as z:
    for info in z.infolist():
        name = info.filename
        if name.endswith("/"):
            continue
        if name.endswith(".class") or name.endswith((".SF", ".RSA")):
            continue
        if name == "META-INF/MANIFEST.MF":
            continue
        z.extract(info, dst)
PYEOF
cd "$BUILD/paho-res"
zip -q -r "$BUILD/app-unsigned.apk" .
cd "$APP"

echo "== 6b. add ML Kit native lib + model assets (1.0.45 read_chat) =="
# .so 和 .tflite 模型都要用 -0 不压缩存放（见 0b 的说明）。
# 注意：assets 必须带着 "assets/" 前缀打进 APK（ML Kit 按这个路径读模型），
# 所以从 $MLKIT_BUILD 里按目录名打包，而不是 cd 进 assets 再打包 "."。
cd "$MLKIT_BUILD"
zip -q -0 -r "$BUILD/app-unsigned.apk" lib assets
cd "$APP"

echo "== 7. zipalign =="
"$BT/zipalign" -f 4 "$BUILD/app-unsigned.apk" "$BUILD/app-aligned.apk"

echo "== 8. sign (debug keystore, generated once) =="
KS="$APP/debug.keystore"
if [ ! -f "$KS" ]; then
  keytool -genkeypair -keystore "$KS" -alias androiddebugkey \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass android -keypass android \
    -dname "CN=Android Debug,O=Android,C=US" -noprompt
fi
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android \
  --out "$BUILD/momo-helper-$VERSION_NAME-debug.apk" "$BUILD/app-aligned.apk"

echo "== 9. verify =="
"$BT/apksigner" verify --verbose "$BUILD/momo-helper-$VERSION_NAME-debug.apk"
"$BT/aapt2" dump badging "$BUILD/momo-helper-$VERSION_NAME-debug.apk" | head -12
ls -la "$BUILD/momo-helper-$VERSION_NAME-debug.apk"
echo "BUILD OK"
