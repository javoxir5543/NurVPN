# ====================================================================
# NurVPN - R8 qoidalari  [NV-DEPS-02]
#
# AGP'ning proguard-android-optimize.txt (enum, Parcelable, native, View) va AAPT2 qoidalari
# (Manifest va layout'dagi klasslar) AVTOMATIK qo'shiladi; AndroidX, Material, ZXing va biometric
# o'z "consumer" qoidalarini olib keladi. Shu sababli ilova paketlari (core, storage, parser,
# config, util, ui) va kutubxonalar uchun keng "-keep ... { *; }" qoidalari OLIB TASHLANDI:
# ilovada reflection / Gson / JNI yo'q (libbox bundan mustasno), shuning uchun R8 ularni
# kichraytiradi, optimallashtiradi va nomlarini qisqartiradi. Eski fayl: .fix-backups/ ichida.
# ====================================================================

# 1. libbox (sing-box Go + gomobile JNI): Go tomoni klass va metod NOMLARI bo'yicha chaqiradi.
-keep class io.nekohasekai.libbox.** { *; }
-keep class go.** { *; }
# libbox interfeyslarini amalga oshiruvchi ilova klasslari (PlatformInterface, CommandServerHandler, ...)
-keepclassmembers class * implements io.nekohasekai.libbox.** { *; }
-dontwarn io.nekohasekai.libbox.**
-dontwarn go.**

# 2. Fragment'lar jarayon o'ldirilgandan keyin FragmentManager tomonidan reflection bilan tiklanadi
-keepclassmembers class * extends androidx.fragment.app.Fragment { public <init>(); }

# 3. Crash log: stack trace'da fayl nomi va qator raqami qolsin
-keepattributes SourceFile,LineNumberTable,*Annotation*
-renamesourcefileattribute SourceFile

# 4. Release'da Log.v/d/i va Kotlin parametr-tekshiruvlarini olib tashlash (kichikroq, tezroq kod).
#    Diqqat: `!!` ishlatadigan Intrinsics.checkNotNull(Object) ATAYLAB tegilmaydi.
-assumenosideeffects class android.util.Log {
    public static *** v(...);
    public static *** d(...);
    public static *** i(...);
}
-assumenosideeffects class kotlin.jvm.internal.Intrinsics {
    public static void checkNotNullParameter(java.lang.Object, java.lang.String);
    public static void checkParameterIsNotNull(java.lang.Object, java.lang.String);
    public static void checkNotNullExpressionValue(java.lang.Object, java.lang.String);
    public static void checkExpressionValueIsNotNull(java.lang.Object, java.lang.String);
    public static void checkReturnedValueIsNotNull(java.lang.Object, java.lang.String);
    public static void checkFieldIsNotNull(java.lang.Object, java.lang.String);
}

# 5. Ogohlantirishlar (hajmga ta'sir qilmaydi; kutubxonalarning ixtiyoriy bog'liqliklari uchun)
-dontwarn kotlin.**
-dontwarn kotlinx.**
-dontwarn androidx.**
-dontwarn com.google.android.material.**
-dontwarn com.google.zxing.**
-dontwarn com.journeyapps.barcodescanner.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn javax.annotation.**
-dontwarn java.lang.invoke.**
-dontwarn sun.misc.**
