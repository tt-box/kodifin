package io.github.ttbox.kodifin.voice

import io.github.ttbox.kodifin.model.RemoteKey
import io.github.ttbox.kodifin.voice.VoiceCommand.Key
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VoiceCommandParserTest {

    private fun assertParses(expected: VoiceCommand, vararg phrases: String) = phrases.forEach {
        assertEquals("« $it »", expected, VoiceCommandParser.parse(it))
    }

    @Test
    fun `touches de navigation`() {
        assertParses(Key(RemoteKey.UP), "haut", "En haut", "vers le haut")
        assertParses(Key(RemoteKey.DOWN), "bas", "descends")
        assertParses(Key(RemoteKey.LEFT), "gauche", "à gauche")
        assertParses(Key(RemoteKey.RIGHT), "droite", "À droite !")
        assertParses(Key(RemoteKey.SELECT), "OK", "valide", "Entrée")
        assertParses(Key(RemoteKey.BACK), "retour", "en arrière")
        assertParses(Key(RemoteKey.HOME), "accueil", "écran d'accueil")
        assertParses(Key(RemoteKey.MENU), "menu")
        assertParses(Key(RemoteKey.INFO), "infos")
    }

    @Test
    fun `transport et volume`() {
        assertParses(VoiceCommand.Pause, "pause", "mets en pause", "Pause, s'il te plaît")
        assertParses(VoiceCommand.Resume, "lecture", "reprends la lecture", "continue")
        assertParses(Key(RemoteKey.STOP), "stop", "arrête la lecture")
        assertParses(Key(RemoteKey.NEXT), "suivant", "épisode suivant")
        assertParses(Key(RemoteKey.PREVIOUS), "précédent", "chanson précédente")
        assertParses(Key(RemoteKey.FAST_FORWARD), "avance rapide", "avance")
        assertParses(Key(RemoteKey.REWIND), "retour rapide")
        assertParses(Key(RemoteKey.VOLUME_UP), "monte le son", "plus fort", "monte le volume")
        assertParses(Key(RemoteKey.VOLUME_DOWN), "baisse le son", "moins fort")
        assertParses(Key(RemoteKey.MUTE), "coupe le son", "muet", "silence")
    }

    @Test
    fun `formules de politesse retirees`() {
        assertParses(VoiceCommand.Pause, "est-ce que tu peux mettre en pause", "peux-tu mettre en pause merci")
        assertParses(Key(RemoteKey.HOME), "Kodifin, accueil s'il vous plaît")
        assertParses(Key(RemoteKey.DOWN), "je veux bas stp")
    }

    @Test
    fun `repetition d'une touche`() {
        assertParses(Key(RemoteKey.DOWN, 3), "bas trois fois", "bas 3 fois")
        assertParses(Key(RemoteKey.VOLUME_UP, 2), "monte le son deux fois")
        assertParses(Key(RemoteKey.RIGHT, 10), "droite cinquante fois")
        // « pause deux fois » n'est pas une touche répétable : non comprise.
        assertEquals(VoiceCommand.Unknown("pause deux fois"), VoiceCommandParser.parse("pause deux fois"))
    }

    @Test
    fun `volume absolu`() {
        assertParses(VoiceCommand.SetVolume(30), "volume à 30", "mets le volume à trente", "son à 30 %", "volume 30%")
        assertParses(VoiceCommand.SetVolume(25), "règle le son sur vingt-cinq pour cent")
        assertParses(VoiceCommand.SetVolume(100), "volume à cent", "volume à 250")
        assertParses(VoiceCommand.SetVolume(0), "volume à zéro")
    }

    @Test
    fun `sauts relatifs`() {
        assertParses(VoiceCommand.Seek(30_000), "avance de 30 secondes", "avance de trente secondes")
        assertParses(VoiceCommand.Seek(-10_000), "recule de dix secondes", "reviens 10 secondes en arrière")
        assertParses(VoiceCommand.Seek(-60_000), "recule d'une minute")
        assertParses(VoiceCommand.Seek(120_000), "saute deux minutes")
        assertParses(VoiceCommand.Seek(60_000), "avance d'une minute")
    }

    @Test
    fun `pistes et chapitres`() {
        assertParses(VoiceCommand.NextSubtitle, "sous-titres suivants", "change les sous-titres")
        assertParses(VoiceCommand.NextAudio, "langue suivante", "change de langue")
        assertParses(VoiceCommand.NextChapter, "chapitre suivant")
        assertParses(VoiceCommand.PreviousChapter, "chapitre précédent")
    }

    @Test
    fun `recherche et lecture gardent le titre d'origine`() {
        assertParses(VoiceCommand.Search("Inception"), "cherche Inception", "recherche le film Inception")
        assertParses(VoiceCommand.Search("Amélie Poulain"), "trouve-moi Amélie Poulain")
        assertParses(VoiceCommand.Play("Dark"), "lance la série Dark", "mets Dark")
        assertParses(VoiceCommand.Play("Le Seigneur des anneaux"), "lance le film Le Seigneur des anneaux")
        assertParses(VoiceCommand.Play("Daft Punk"), "joue Daft Punk s'il te plaît")
        assertParses(VoiceCommand.Play("Dark"), "mets-moi la série Dark")
        // Le dernier mot reste, même s'il ressemble à un article.
        assertParses(VoiceCommand.Play("film"), "lance film")
    }

    @Test
    fun `phrases non comprises`() {
        assertEquals(VoiceCommand.Unknown("bonjour"), VoiceCommandParser.parse("bonjour"))
        assertEquals(VoiceCommand.Unknown("..."), VoiceCommandParser.parse("  ...  "))
        assertEquals(VoiceCommand.Unknown("cherche"), VoiceCommandParser.parse("cherche"))
        assertEquals(VoiceCommand.Unknown("volume à beaucoup"), VoiceCommandParser.parse("volume à beaucoup"))
    }

    @Test
    fun `nombres en lettres`() {
        fun n(s: String) = VoiceCommandParser.parseNumber(s.split(' '))
        assertEquals(21, n("vingt et un"))
        assertEquals(71, n("soixante et onze"))
        assertEquals(80, n("quatre vingts"))
        assertEquals(95, n("quatre vingt quinze"))
        assertEquals(100, n("cent"))
        assertEquals(42, n("42%"))
        assertNull(n("beaucoup"))
        assertNull(VoiceCommandParser.parseNumber(emptyList()))
    }

    @Test
    fun `normalisation`() {
        assertEquals("oeuvre a l ecran", normalizeVoice("Œuvre à l'écran !"))
        assertEquals("30%", normalizeVoice(" 30% "))
    }
}
