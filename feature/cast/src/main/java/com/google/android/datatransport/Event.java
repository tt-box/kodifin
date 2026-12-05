/*
 * Stub no-op de datatransport (télémétrie Google) pour le SDK Google Cast : événement.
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

/**
 * Événement de données ou de télémétrie. Les fabriques reproduisent les 24 surcharges de l'API
 * d'origine (priorité DEFAULT / VERY_LOW / HIGHEST) ; l'événement n'est qu'une valeur jetée.
 */
public abstract class Event<T> {
    public Event() {
    }

    public abstract Integer getCode();

    public abstract T getPayload();

    public abstract Priority getPriority();

    public abstract ProductData getProductData();

    public abstract EventContext getEventContext();

    public static <T> Event<T> ofData(int code, T payload, ProductData productData, EventContext eventContext) {
        return new Value<>(Integer.valueOf(code), payload, Priority.DEFAULT, productData, eventContext);
    }

    public static <T> Event<T> ofData(int code, T payload, ProductData productData) {
        return new Value<>(Integer.valueOf(code), payload, Priority.DEFAULT, productData, null);
    }

    public static <T> Event<T> ofData(int code, T payload, EventContext eventContext) {
        return new Value<>(Integer.valueOf(code), payload, Priority.DEFAULT, null, eventContext);
    }

    public static <T> Event<T> ofData(int code, T payload) {
        return new Value<>(Integer.valueOf(code), payload, Priority.DEFAULT, null, null);
    }

    public static <T> Event<T> ofData(T payload, ProductData productData, EventContext eventContext) {
        return new Value<>(null, payload, Priority.DEFAULT, productData, eventContext);
    }

    public static <T> Event<T> ofData(T payload, ProductData productData) {
        return new Value<>(null, payload, Priority.DEFAULT, productData, null);
    }

    public static <T> Event<T> ofData(T payload, EventContext eventContext) {
        return new Value<>(null, payload, Priority.DEFAULT, null, eventContext);
    }

    public static <T> Event<T> ofData(T payload) {
        return new Value<>(null, payload, Priority.DEFAULT, null, null);
    }

    public static <T> Event<T> ofTelemetry(int code, T payload, ProductData productData, EventContext eventContext) {
        return new Value<>(Integer.valueOf(code), payload, Priority.VERY_LOW, productData, eventContext);
    }

    public static <T> Event<T> ofTelemetry(int code, T payload, ProductData productData) {
        return new Value<>(Integer.valueOf(code), payload, Priority.VERY_LOW, productData, null);
    }

    public static <T> Event<T> ofTelemetry(int code, T payload, EventContext eventContext) {
        return new Value<>(Integer.valueOf(code), payload, Priority.VERY_LOW, null, eventContext);
    }

    public static <T> Event<T> ofTelemetry(int code, T payload) {
        return new Value<>(Integer.valueOf(code), payload, Priority.VERY_LOW, null, null);
    }

    public static <T> Event<T> ofTelemetry(T payload, ProductData productData, EventContext eventContext) {
        return new Value<>(null, payload, Priority.VERY_LOW, productData, eventContext);
    }

    public static <T> Event<T> ofTelemetry(T payload, ProductData productData) {
        return new Value<>(null, payload, Priority.VERY_LOW, productData, null);
    }

    public static <T> Event<T> ofTelemetry(T payload, EventContext eventContext) {
        return new Value<>(null, payload, Priority.VERY_LOW, null, eventContext);
    }

    public static <T> Event<T> ofTelemetry(T payload) {
        return new Value<>(null, payload, Priority.VERY_LOW, null, null);
    }

    public static <T> Event<T> ofUrgent(int code, T payload, ProductData productData, EventContext eventContext) {
        return new Value<>(Integer.valueOf(code), payload, Priority.HIGHEST, productData, eventContext);
    }

    public static <T> Event<T> ofUrgent(int code, T payload, ProductData productData) {
        return new Value<>(Integer.valueOf(code), payload, Priority.HIGHEST, productData, null);
    }

    public static <T> Event<T> ofUrgent(int code, T payload, EventContext eventContext) {
        return new Value<>(Integer.valueOf(code), payload, Priority.HIGHEST, null, eventContext);
    }

    public static <T> Event<T> ofUrgent(int code, T payload) {
        return new Value<>(Integer.valueOf(code), payload, Priority.HIGHEST, null, null);
    }

    public static <T> Event<T> ofUrgent(T payload, ProductData productData, EventContext eventContext) {
        return new Value<>(null, payload, Priority.HIGHEST, productData, eventContext);
    }

    public static <T> Event<T> ofUrgent(T payload, ProductData productData) {
        return new Value<>(null, payload, Priority.HIGHEST, productData, null);
    }

    public static <T> Event<T> ofUrgent(T payload, EventContext eventContext) {
        return new Value<>(null, payload, Priority.HIGHEST, null, eventContext);
    }

    public static <T> Event<T> ofUrgent(T payload) {
        return new Value<>(null, payload, Priority.HIGHEST, null, null);
    }

    private static final class Value<T> extends Event<T> {
        private final Integer code;
        private final T payload;
        private final Priority priority;
        private final ProductData productData;
        private final EventContext eventContext;

        Value(Integer code, T payload, Priority priority, ProductData productData, EventContext eventContext) {
            this.code = code;
            this.payload = payload;
            this.priority = priority;
            this.productData = productData;
            this.eventContext = eventContext;
        }

        @Override
        public Integer getCode() {
            return code;
        }

        @Override
        public T getPayload() {
            return payload;
        }

        @Override
        public Priority getPriority() {
            return priority;
        }

        @Override
        public ProductData getProductData() {
            return productData;
        }

        @Override
        public EventContext getEventContext() {
            return eventContext;
        }
    }
}
