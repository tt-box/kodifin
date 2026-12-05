/*
 * Stub no-op de datatransport (télémétrie Google) pour le SDK Google Cast : destination CCT.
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
package com.google.android.datatransport.cct;

import com.google.android.datatransport.Encoding;
import com.google.android.datatransport.runtime.EncodedDestination;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Destination CCT (serveurs de télémétrie Google dans l'original). Le stub ne contient
 * volontairement aucune URL ni clé : les instances par défaut n'ont ni point d'accès ni clé.
 */
public final class CCTDestination implements EncodedDestination {
    public static final CCTDestination INSTANCE = new CCTDestination(null, null);
    public static final CCTDestination LEGACY_INSTANCE = new CCTDestination(null, null);

    private static final Set<Encoding> ENCODINGS =
            Collections.unmodifiableSet(new LinkedHashSet<>(Arrays.asList(Encoding.of("proto"), Encoding.of("json"))));

    private final String endPoint;
    private final String apiKey;

    public CCTDestination(String endPoint, String apiKey) {
        this.endPoint = endPoint;
        this.apiKey = apiKey;
    }

    @Override
    public String getName() {
        return "cct";
    }

    @Override
    public byte[] getExtras() {
        return null;
    }

    @Override
    public Set<Encoding> getSupportedEncodings() {
        return ENCODINGS;
    }

    public String getAPIKey() {
        return apiKey;
    }

    public String getEndPoint() {
        return endPoint;
    }

    public byte[] asByteArray() {
        return new byte[0];
    }

    public static CCTDestination fromByteArray(byte[] bytes) {
        return INSTANCE;
    }
}
