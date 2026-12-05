# Le SDK Cast instancie le fournisseur d'options par réflexion.
-keep class io.github.ttbox.kodifin.cast.CastOptionsProvider { *; }

# Stubs no-op datatransport : le SDK Cast y fait référence à l'exécution (noms obligatoires).
-keep class com.google.android.datatransport.** { *; }
