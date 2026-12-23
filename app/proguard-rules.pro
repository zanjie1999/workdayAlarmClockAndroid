# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Uncomment this to preserve the line number information for
# debugging stack traces.
#-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile
-keep class com.zyyme.workdayalarmclock.MeDeviceAdminReceiver { *; }

# Conscrypt 会反射探测平台自带的 JSSE 实现（4.4 与 4.3 及以下是两个不同的类），
# 编译期在 android.jar 里看不到，运行期存在，忽略即可
-dontwarn com.android.org.conscrypt.SSLParametersImpl
-dontwarn org.apache.harmony.xnet.provider.jsse.SSLParametersImpl

# 小智AI：WebSocket 与 Opus 都靠反射/动态加载，不能混淆
-keep class org.java_websocket.** { *; }
-keep class io.github.jaredmdobson.concentus.** { *; }
# libopus 的 JNI 函数名带类名，这个类不能被混淆改名
-keep class com.zyyme.workdayalarmclock.xiaozhi.NativeOpusCodec { *; }
-dontwarn org.slf4j.**
-dontwarn io.github.jaredmdobson.concentus.**
-dontwarn org.java_websocket.**

# 语音唤醒插件：插件是独立 APK，里面的类实现的是**包名+类名**的 WakeWordHost。
# 主包这边一旦被混淆成 e2.a，插件的实现类就 checkcast 不过去
# （java.lang.ClassCastException: WakeWordEngine cannot be cast to e2.a）。
# 这两个包里的接口全是跨 APK 的类型契约，跟着改名字一律会断，统一整包保留。
-keep interface com.zyyme.workdayalarmclock.wake.** { *; }
-keep class com.zyyme.workdayalarmclock.wake.** { *; }
-keep class com.zyyme.workdayalarmclock.xiaozhi.wake.VoiceWakeBridge { *; }
