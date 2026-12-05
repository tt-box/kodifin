/*
 * Stub no-op de datatransport (télémétrie Google) pour le SDK Google Cast : contexte d'événement.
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

import java.util.List;

/** Contexte d'un événement (identifiants d'expérience…) ; simple valeur, jamais transmise. */
public abstract class EventContext {
    public EventContext() {
    }

    public abstract String getPseudonymousId();

    public abstract byte[] getExperimentIdsClear();

    public abstract byte[] getExperimentIdsEncrypted();

    public abstract List<byte[]> getExperimentIdsEncryptedList();

    public abstract String getPseudonymousIdUpdateReceiverClassName();

    public static Builder builder() {
        return new ValueBuilder();
    }

    /** Constructeur de contexte, comme l'API d'origine. */
    public abstract static class Builder {
        public Builder() {
        }

        public abstract Builder setPseudonymousId(String pseudonymousId);

        public abstract Builder setExperimentIdsClear(byte[] experimentIdsClear);

        public abstract Builder setExperimentIdsEncrypted(byte[] experimentIdsEncrypted);

        public abstract Builder setExperimentIdsEncryptedList(List<byte[]> experimentIdsEncryptedList);

        public abstract Builder setPseudonymousIdUpdateReceiverClassName(String className);

        public abstract EventContext build();
    }

    private static final class ValueBuilder extends Builder {
        private String pseudonymousId;
        private byte[] experimentIdsClear;
        private byte[] experimentIdsEncrypted;
        private List<byte[]> experimentIdsEncryptedList;
        private String receiverClassName;

        @Override
        public Builder setPseudonymousId(String pseudonymousId) {
            this.pseudonymousId = pseudonymousId;
            return this;
        }

        @Override
        public Builder setExperimentIdsClear(byte[] experimentIdsClear) {
            this.experimentIdsClear = experimentIdsClear;
            return this;
        }

        @Override
        public Builder setExperimentIdsEncrypted(byte[] experimentIdsEncrypted) {
            this.experimentIdsEncrypted = experimentIdsEncrypted;
            return this;
        }

        @Override
        public Builder setExperimentIdsEncryptedList(List<byte[]> experimentIdsEncryptedList) {
            this.experimentIdsEncryptedList = experimentIdsEncryptedList;
            return this;
        }

        @Override
        public Builder setPseudonymousIdUpdateReceiverClassName(String className) {
            this.receiverClassName = className;
            return this;
        }

        @Override
        public EventContext build() {
            return new Value(this);
        }
    }

    private static final class Value extends EventContext {
        private final String pseudonymousId;
        private final byte[] experimentIdsClear;
        private final byte[] experimentIdsEncrypted;
        private final List<byte[]> experimentIdsEncryptedList;
        private final String receiverClassName;

        Value(ValueBuilder b) {
            pseudonymousId = b.pseudonymousId;
            experimentIdsClear = b.experimentIdsClear;
            experimentIdsEncrypted = b.experimentIdsEncrypted;
            experimentIdsEncryptedList = b.experimentIdsEncryptedList;
            receiverClassName = b.receiverClassName;
        }

        @Override
        public String getPseudonymousId() {
            return pseudonymousId;
        }

        @Override
        public byte[] getExperimentIdsClear() {
            return experimentIdsClear;
        }

        @Override
        public byte[] getExperimentIdsEncrypted() {
            return experimentIdsEncrypted;
        }

        @Override
        public List<byte[]> getExperimentIdsEncryptedList() {
            return experimentIdsEncryptedList;
        }

        @Override
        public String getPseudonymousIdUpdateReceiverClassName() {
            return receiverClassName;
        }
    }
}
