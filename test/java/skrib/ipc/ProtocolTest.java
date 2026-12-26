package skrib.ipc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonParser;
import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

class ProtocolTest {
  private static final String HEAD = "\"proto\":\"skrib-ipc\",\"v\":1,";

  @Test
  void parsesValidGesture() throws Exception {
    Protocol.Message m = Protocol.parse("{" + HEAD + "\"type\":\"gesture\",\"seq\":7,\"t\":12,\"gesture\":\"scroll\",\"phase\":\"update\",\"value\":-0.5,\"confidence\":0.9}");
    assertEquals("gesture", m.type());
    assertEquals(7, m.seq());
    assertEquals(-0.5, m.num("value", 0));
    assertEquals("scroll", m.str("gesture", ""));
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "", "not json", "[1]", "{}",
      "{\"proto\":\"x\",\"v\":1,\"type\":\"hello\",\"seq\":1}",
      "{\"proto\":\"skrib-ipc\",\"v\":2,\"type\":\"hello\",\"seq\":1}",
      "{\"proto\":\"skrib-ipc\",\"v\":1,\"type\":\"bogus\",\"seq\":1}",
      "{\"proto\":\"skrib-ipc\",\"v\":1,\"type\":\"hello\"}",
      "{\"proto\":\"skrib-ipc\",\"v\":1,\"type\":\"hello\",\"seq\":0}",
      "{\"proto\":\"skrib-ipc\",\"v\":1,\"type\":\"gesture\",\"seq\":1,\"gesture\":\"scroll\",\"phase\":\"wiggle\"}",
      "{\"proto\":\"skrib-ipc\",\"v\":1,\"type\":\"gesture\",\"seq\":1,\"gesture\":\"scroll\",\"phase\":\"update\",\"value\":5}",
      "{\"proto\":\"skrib-ipc\",\"v\":1,\"type\":\"gesture\",\"seq\":1,\"phase\":\"trigger\"}",
  })
  void rejectsMalformed(String line) {
    assertThrows(Protocol.ProtocolException.class, () -> Protocol.parse(line));
  }

  @Test
  void rejectsOversizeLines() {
    String big = "{" + HEAD + "\"type\":\"pong\",\"seq\":1,\"pad\":\"" + "x".repeat(70_000) + "\"}";
    assertThrows(Protocol.ProtocolException.class, () -> Protocol.parse(big));
  }

  @Test
  void sequenceGuardDropsDuplicatesAndOutOfOrder() {
    Protocol.SequenceGuard g = new Protocol.SequenceGuard();
    assertTrue(g.accept(1));
    assertTrue(g.accept(2));
    assertFalse(g.accept(2));
    assertFalse(g.accept(1));
    assertTrue(g.accept(5));
    assertEquals(2, g.rejected());
    g.reset();
    assertTrue(g.accept(1));
  }

  @Test
  void commandEnvelope() {
    var o = JsonParser.parseString(Protocol.command("preview", Map.of("enabled", true))).getAsJsonObject();
    assertEquals("skrib-ipc", o.get("proto").getAsString());
    assertEquals(1, o.get("v").getAsInt());
    assertEquals("preview", o.get("type").getAsString());
    assertTrue(o.get("enabled").getAsBoolean());
  }
}
