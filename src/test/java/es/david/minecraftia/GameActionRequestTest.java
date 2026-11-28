package es.david.minecraftia;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class GameActionRequestTest {
    @Test void markerPreservesItsNameAndUnderstandsNether() {
        var request = GameActionRequest.parse("marca aquí como «Bioma de los árboles» y también en el Nether");
        assertEquals(GameActionRequest.Kind.MARKER, request.kind());
        assertEquals("Bioma de los árboles", request.label());
        assertEquals(GameActionRequest.Icon.TREE, request.icon());
        assertEquals(GameActionRequest.Counterpart.NETHER, request.counterpart());
        assertTrue(request.includeOrigin());
    }

    @Test void usesTheRequestedIconAndUnderstandsPriorChatPhrasing() {
        var request = GameActionRequest.parse("pon un icono en bluemaps y dynmaps y pon Zona de tridentes con icono de tridente"
                + " y lo mismo en el nether en las coordenadas equivalentes");
        assertEquals("Zona de tridentes", request.label());
        assertEquals(GameActionRequest.Icon.TRIDENT, request.icon());
        assertEquals(GameActionRequest.Counterpart.NETHER, request.counterpart());
        assertEquals(GameActionRequest.Icon.CAUTION, GameActionRequest.parse("marca aquí como Zona de chunk cortado").icon());
    }

    @Test void recognizesTheRequestedPortalInBothDimensionsFromTheNether() {
        var request = GameActionRequest.parse("añade en mi posicion del nether y su equivalente en el overwold "
                + "\"portal a cargar mundo nuevo\"");
        assertEquals(GameActionRequest.Kind.MARKER, request.kind());
        assertEquals(GameActionRequest.Counterpart.OVERWORLD, request.counterpart());
        assertTrue(request.includeOrigin());
        assertEquals("portal a cargar mundo nuevo", request.label());
        assertEquals(GameActionRequest.Counterpart.OVERWORLD,
                GameActionRequest.parse("marca aquí como Portal y también en el Overworld").counterpart());
        assertNull(GameActionRequest.parse("¿Cómo añado un marcador en mi posición del Nether?"));
    }

    @Test void recognizesDeathAndARequestToReturn() {
        assertEquals(GameActionRequest.Kind.DEATH, GameActionRequest.parse("¿Dónde he muerto?").kind());
        assertEquals(GameActionRequest.Kind.DEATH,
                GameActionRequest.parse(", te sabes las coordenadas de donde he muerto ?").kind());
        assertEquals(GameActionRequest.Kind.RETURN_THERE, GameActionRequest.parse("teletraspórtame ahí plis").kind());
        assertEquals(GameActionRequest.Kind.RETURN, GameActionRequest.parse("vuelve a mi última muerte").kind());
    }

    @Test void savesNamedCurrentPositionWithOrWithoutAColon() {
        var request = GameActionRequest.parse("guarda en mi posicion actual : portal Inutil");
        assertEquals(GameActionRequest.Kind.MARKER, request.kind());
        assertEquals("portal Inutil", request.label());
        assertEquals(GameActionRequest.Counterpart.NONE, request.counterpart());
        assertTrue(request.includeOrigin());
        assertEquals("Mi casa", GameActionRequest.parse("guarda aquí como Mi casa").label());
        assertEquals("Mirador", GameActionRequest.parse("guarda en mi ubicación actual: Mirador").label());
        assertEquals("Base", GameActionRequest.parse("guarda un marcador: Base").label());
        assertNull(GameActionRequest.parse("guarda la partida"));
        assertNull(GameActionRequest.parse("¿Cómo guardo mi posición actual?"));
    }

    @Test void movesThePointToTheRequestedDimensionWithoutCopyingTheOrigin() {
        var request = GameActionRequest.parse("guarda mi posicion pero en equivalente en overwold"
                + " en dynmap y bluemaps y pon granja de guardianes");
        assertEquals(GameActionRequest.Kind.MARKER, request.kind());
        assertEquals("granja de guardianes", request.label());
        assertEquals(GameActionRequest.Counterpart.OVERWORLD, request.counterpart());
        assertFalse(request.includeOrigin());
        var reverse = GameActionRequest.parse("marca aquí pero solo en el equivalente del Nether como Portal");
        assertEquals("Portal", reverse.label());
        assertEquals(GameActionRequest.Counterpart.NETHER, reverse.counterpart());
        assertFalse(reverse.includeOrigin());
        assertFalse(GameActionRequest.parse("guarda mi posición solo en el Overworld: Portal").includeOrigin());
        assertThrows(IllegalArgumentException.class,
                () -> GameActionRequest.parse("guarda mi posición pero en equivalente en otro mundo como Portal"));
    }

    @Test void normalQuestionsAndArbitraryCommandsCannotBecomeActions() {
        assertNull(GameActionRequest.parse("¿Cómo marco un bioma?"));
        assertNull(GameActionRequest.parse("ejecuta tp otro 0 100 0"));
        assertNull(GameActionRequest.parse("op davidmotog"));
        assertThrows(IllegalArgumentException.class, () -> GameActionRequest.parse("marca <script>alert(1)</script>"));
        assertThrows(IllegalArgumentException.class, () -> GameActionRequest.parse("marca aquí como "));
    }
}
