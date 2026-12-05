/*
 * Stub no-op de datatransport (télémétrie Google) pour le SDK Google Cast : données produit.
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

/** Identifiant produit joint à un événement ; simple valeur. */
public abstract class ProductData {
    public ProductData() {
    }

    public abstract Integer getProductId();

    public static ProductData withProductId(Integer productId) {
        return new Value(productId);
    }

    private static final class Value extends ProductData {
        private final Integer productId;

        Value(Integer productId) {
            this.productId = productId;
        }

        @Override
        public Integer getProductId() {
            return productId;
        }
    }
}
