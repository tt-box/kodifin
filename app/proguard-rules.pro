# kotlinx.serialization : conserver les sérialiseurs générés.
-keepattributes *Annotation*, InnerClasses
-keepclassmembers @kotlinx.serialization.Serializable class ** {
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclasseswithmembers class ** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Une erreur non typée est affichée avec le nom de sa classe (ErrorText.kt) : il doit rester lisible.
-keepnames class * extends java.lang.Throwable

# Widgets Glance : les ActionCallback sont instanciés par réflexion (nom de classe, constructeur
# sans argument) quand l'utilisateur appuie sur une commande du widget.
-keep class * implements androidx.glance.appwidget.action.ActionCallback { <init>(); }

# WorkManager et Room (tirés par Glance) instancient ces classes par réflexion dès le démarrage. Filet :
# leurs propres règles ne gardent pas toujours le constructeur, et son absence empêche l'application de s'ouvrir.
-keep class * extends androidx.room.RoomDatabase { <init>(); }
-keep class * extends androidx.work.InputMerger { <init>(); }

# L'état sauvegardé (rememberSaveable) sérialise les enums avec le nom de leur classe et survit à une mise à
# jour : un nom obfusqué différemment d'une version à l'autre ferait échouer sa restauration.
-keepnames,allowoptimization enum io.github.ttbox.kodifin.**
