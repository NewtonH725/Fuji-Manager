# Bridge JNI chiamato e registrato da libfujijni.so
-keep class com.fujimanager.nativeptp.FujiNativeBridge {
    *;
}

# Modello istanziato via FindClass + GetMethodID("<init>") in JNI_OnLoad (fuji_jni.c)
-keep class com.fujimanager.nativeptp.NativeObjectInfo {
    public <init>(int, int, int, long, java.lang.String, java.lang.String, int, int, int);
    *;
}
