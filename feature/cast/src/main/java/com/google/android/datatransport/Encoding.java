/*
 * Stub no-op de datatransport (télémétrie Google) pour le SDK Google Cast : encodage de la charge utile.
 *
 * Kodifin exclut la vraie bibliothèque (zéro traceur, voir app/build.gradle.kts). Le SDK Cast la
 * référence pourtant et plante sans elle dès que Google active son analytics par flag distant.
 * Ces classes reproduisent l'API publique de datatransport 5.0.0 à l'identique (noms, signatures
 * JVM), sans aucun envoi ni stockage. Écrites en Java pour que le bytecode corresponde exactement
 * à l'API d'origine (types encapsulés, méthodes statiques, pas de classes Companion).
 *
 * Garde-fous (feature/cast/src/test/.../cast/Datatransport*Test.kt) : compatibilité avec chaque
 * référence du SDK Cast, conformité à l'API 5.0.0, absence de réseau / I/O / thread.
 */
package com.google.android.datatransport;

import java.util.Objects;

/** Encodage déclaré par l'appelant (« proto », « json »…), conservé comme simple nom. */
public final class Encoding {
    private final String name;

    private Encoding(String name) {
        this.name = Objects.requireNonNull(name, "name");
    }

    public static Encoding of(String name) {
        return new Encoding(name);
    }

    public String getName() {
        return name;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof Encoding && name.equals(((Encoding) other).name);
    }

    @Override
    public int hashCode() {
        return name.hashCode();
    }

    // Pas de concaténation « + » : elle passerait par invokedynamic, interdit dans les stubs.
    @Override
    public String toString() {
        return "Encoding{name=\"".concat(name).concat("\"}");
    }
}
