# Keep Shizuku UserService entry points and JNI native methods
-keep class id.framepulse.nativeopt.system.ShellUserService { *; }
-keep class id.framepulse.nativeopt.native.NativeEngine { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}
