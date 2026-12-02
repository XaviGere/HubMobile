# Chaquopy invoca clases Java/Kotlin por reflexión y JNI.
# Estas reglas complementan las consumer-rules del propio plugin.
-keep class com.chaquo.python.** { *; }
-dontwarn org.jetbrains.annotations.NotNull

# Las interfaces AIDL y el worker se atraviesan por Binder y por reflexión.
-keep class com.modularhub.app.ipc.** { *; }
-keep class com.modularhub.app.worker.** { *; }

# Python llama por nombre a onLog/onState/syscall en el Stub concreto.
-keep class * extends com.modularhub.app.ipc.ICoreCallback$Stub { *; }
