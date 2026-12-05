/*
 * Stub no-op de datatransport (télémétrie Google) pour le SDK Google Cast : fabrique de transports.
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

/** Fabrique de transports ; les stubs renvoient toujours un transport inerte. */
public interface TransportFactory {
    /** Surcharge dépréciée de l'API d'origine (encodage implicite). */
    @Deprecated
    <T> Transport<T> getTransport(String name, Class<T> payloadType, Transformer<T, byte[]> payloadTransformer);

    <T> Transport<T> getTransport(
            String name, Class<T> payloadType, Encoding payloadEncoding, Transformer<T, byte[]> payloadTransformer);
}
