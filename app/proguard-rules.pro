# kotlinx.serialization : conserver les sérialiseurs générés.
-keepattributes *Annotation*, InnerClasses
-keepclassmembers @kotlinx.serialization.Serializable class ** {
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclasseswithmembers class ** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Télémétrie Google retirée volontairement (voir app/build.gradle.kts) : le SDK Cast y fait
# référence pour ses statistiques d'usage. Les classes réelles sont absentes ; les stubs
# no-op de :feature:cast (com.google.android.datatransport) fournissent les mêmes noms.
-dontwarn com.google.android.datatransport.**
-dontwarn com.google.firebase.encoders.**

# dadb (ADB) : classes chargées dynamiquement par okio / BouncyCastle optionnel.
-dontwarn org.bouncycastle.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**

# Widgets Glance : les ActionCallback sont instanciés par réflexion (nom de classe, constructeur
# sans argument) quand l'utilisateur appuie sur une commande du widget.
-keep class * implements androidx.glance.appwidget.action.ActionCallback { <init>(); }
