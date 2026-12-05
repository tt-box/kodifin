/*
 * Stub no-op de datatransport (télémétrie Google) pour le SDK Google Cast : runtime.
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
package com.google.android.datatransport.runtime;

import android.content.Context;
import com.google.android.datatransport.Encoding;
import com.google.android.datatransport.Event;
import com.google.android.datatransport.Transformer;
import com.google.android.datatransport.Transport;
import com.google.android.datatransport.TransportFactory;
import com.google.android.datatransport.TransportScheduleCallback;

/**
 * Remplace le runtime exclu du build : ni base locale, ni planification, ni envoi. Les méthodes
 * internes de l'original (getUploader, send(SendRequest…)) ne sont pas reproduites : si le SDK
 * Cast venait à les appeler, DatatransportSdkCompatibilityTest échouerait.
 */
public class TransportRuntime {
    private static final TransportRuntime INSTANCE = new TransportRuntime();
    private static final TransportFactory NOOP_FACTORY = new NoopFactory();

    private TransportRuntime() {
    }

    /** Aucune initialisation. */
    public static void initialize(Context applicationContext) {
    }

    public static TransportRuntime getInstance() {
        return INSTANCE;
    }

    /** Surcharge dépréciée de l'API d'origine. */
    @Deprecated
    public TransportFactory newFactory(String backendName) {
        return NOOP_FACTORY;
    }

    public TransportFactory newFactory(Destination destination) {
        return NOOP_FACTORY;
    }

    private static final class NoopFactory implements TransportFactory {
        @Override
        @Deprecated
        public <T> Transport<T> getTransport(String name, Class<T> payloadType, Transformer<T, byte[]> transformer) {
            return new NoopTransport<>();
        }

        @Override
        public <T> Transport<T> getTransport(
                String name, Class<T> payloadType, Encoding payloadEncoding, Transformer<T, byte[]> transformer) {
            return new NoopTransport<>();
        }
    }

    private static final class NoopTransport<T> implements Transport<T> {
        @Override
        public void send(Event<T> event) {
        }

        /** Rien n'est planifié ; le rappel reçoit un succès pour ne jamais bloquer l'appelant. */
        @Override
        public void schedule(Event<T> event, TransportScheduleCallback callback) {
            if (callback != null) {
                callback.onSchedule(null);
            }
        }
    }
}
