# OpenHC release 混淆/裁剪规则。
#
# 应用组件（Activity/Service/Receiver/Provider/Application）由 Android Gradle 插件
# 从 AndroidManifest.xml 自动生成 keep 规则，不需要在这里重复列出。
# 代码里用到的反射目标都是 Android 系统类（BluetoothAdapter、SystemProperties 等），
# 不属于本包，不会被 R8 改名或裁掉。
#
# BouncyCastle 只用到轻量级 API，由源码直接引用（AES-GCM、X25519、Ed25519），
# 其余算法（PQC、X.509、PKIX 等）与安卓运行时用不到，全部交给 R8 裁掉。
-dontwarn org.bouncycastle.**
-dontwarn javax.naming.**
-dontwarn java.awt.**

# 保留 Kotlin 协程主线程调度器的服务发现入口（部分 R8 版本会连服务实现一起改名/裁掉）。
-keep class kotlinx.coroutines.android.AndroidDispatcherFactory { <init>(); }