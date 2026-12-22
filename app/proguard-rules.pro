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
