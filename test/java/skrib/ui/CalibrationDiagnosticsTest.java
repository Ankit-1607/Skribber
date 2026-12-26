package skrib.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

/** Practice preview wording: tells a missed stroke from an event the policy held back. */
class CalibrationDiagnosticsTest {
  private static JsonObject j(String s) {
    return JsonParser.parseString(s.replace('\'', '"')).getAsJsonObject();
  }

  @Test
  void rejectedSwipeShowsTheReason() {
    String[] d = CalibrationDialog.describe(
        j("{'pose':'relaxed','stroke':'idle','swipe_rejection':'no_rest_before','swipe_result_age_ms':1200,'scroll':'ready','scroll_stop':null}"),
        j("{'discrete':'IDLE','continuous':'IDLE','armed':true,'paused':false}"));
    assertEquals("Last swipe: not counted, the hand was not at rest before the stroke (1.2 s ago)", d[0]);
    assertEquals("Scroll: ready, flick your fingers up or down", d[1]);
    assertEquals("", d[2]);
  }

  @Test
  void holdAndPolicyStateAreExplained() {
    String[] d = CalibrationDialog.describe(
        j("{'stroke':'idle','swipe_rejection':null,'swipe_result_age_ms':300,'scroll':'hold','scroll_stop':null}"),
        j("{'discrete':'IDLE','continuous':'ACTIVE','armed':true,'paused':false}"));
    assertEquals("Last swipe: recognised (0.3 s ago)", d[0]);
    assertEquals("Scroll: scrolling while your fingers stay there", d[1]);
    assertEquals("Scrolling: swipes are ignored until it stops", d[2]);
    d = CalibrationDialog.describe(j("{'stroke':'idle','scroll':'settling','scroll_stop':'returned'}"),
        j("{'discrete':'IDLE','continuous':'IDLE','armed':false,'paused':false}"));
    assertEquals("Last swipe: -", d[0]);
    assertTrue(d[1].endsWith("(last stop: fingers came back)"), d[1]);
    assertEquals("Hold your hand still for a moment before the next swipe", d[2]);
  }

  @Test
  void olderWorkerWithoutDiagnosticsIsHandled() {
    String[] d = CalibrationDialog.describe(null, null);
    assertEquals("Last swipe: -", d[0]);
  }
}
