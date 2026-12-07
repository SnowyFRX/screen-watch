# ============ OpenCV ============
# Java 包装类与 native 层互相调用，且大量依赖类名/方法名查找，整体保留
-keep class org.opencv.** { *; }
-dontwarn org.opencv.**

# ============ ML Kit 文字识别 ============
# 各 AAR 自带 consumer 规则（proto 反射字段、native 方法名）。这里再兜一层，
# 避免混淆后 OCR 初始化失败或运行时崩溃；代价只有几百 KB 的 dex。
-keep class com.google.mlkit.** { *; }
-keep class com.google.android.gms.internal.mlkit_** { *; }
-dontwarn com.google.mlkit.**
-dontwarn com.google.android.gms.**

# native 方法名不能被混淆，否则 UnsatisfiedLinkError
-keepclasseswithmembernames class * {
    native <methods>;
}
