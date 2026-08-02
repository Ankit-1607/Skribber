package skrib.ipc;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.util.Map;
import java.util.Set;

/**
 * Skrib worker protocol v1 (see docs/PROTOCOL.md): newline-delimited JSON objects.
 * Worker to app messages carry {@code proto, v, type, seq, t}; app to worker commands carry
 * {@code proto, v, type} plus fields.
 */
public final class Protocol {
  public static final String NAME = "skrib-ipc";
  public static final int VERSION = 1;
  public static final int MAX_LINE_CHARS = 64 * 1024;

  public static final Set<String> EVENT_TYPES =
      Set.of("hello", "status", "gesture", "telemetry", "preview", "error", "pong", "bye");
  public static final Set<String> GESTURE_PHASES = Set.of("trigger", "start", "update", "end");

  private static final Gson GSON = new Gson();

  private Protocol() {}

  public static final class ProtocolException extends Exception {
    private static final long serialVersionUID = 1L;
    public ProtocolException(String msg) { super(msg); }
  }

  /** A validated worker to app message. */
  public record Message(String type, long seq, long t, JsonObject body) {
    public String str(String key, String def) {
      JsonElement e = body.get(key);
      return e != null && e.isJsonPrimitive() ? e.getAsString() : def;
    }

    public double num(String key, double def) {
      JsonElement e = body.get(key);
      return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isNumber() ? e.getAsDouble() : def;
    }

    public boolean bool(String key, boolean def) {
      JsonElement e = body.get(key);
      return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isBoolean() ? e.getAsBoolean() : def;
    }
  }

  public static Message parse(String line) throws ProtocolException {
    if (line == null) throw new ProtocolException("null line");
    if (line.length() > MAX_LINE_CHARS) throw new ProtocolException("line too long");
    JsonObject o;
    try {
      JsonElement e = JsonParser.parseString(line);
      if (!e.isJsonObject()) throw new ProtocolException("not a JSON object");
      o = e.getAsJsonObject();
    } catch (JsonParseException | IllegalStateException e) {
      throw new ProtocolException("malformed JSON");
    }
    if (!NAME.equals(stringOrNull(o, "proto"))) throw new ProtocolException("wrong or missing protocol name");
    if (!o.has("v") || !isInt(o.get("v")) || o.get("v").getAsInt() != VERSION) {
      throw new ProtocolException("unsupported protocol version " + o.get("v"));
    }
    String type = stringOrNull(o, "type");
    if (type == null || !EVENT_TYPES.contains(type)) throw new ProtocolException("unknown message type " + type);
    if (!o.has("seq") || !isInt(o.get("seq")) || o.get("seq").getAsLong() <= 0) throw new ProtocolException("missing seq");
    long t = o.has("t") && isInt(o.get("t")) ? o.get("t").getAsLong() : 0L;
    if ("gesture".equals(type)) {
      String g = stringOrNull(o, "gesture");
      String phase = stringOrNull(o, "phase");
      if (g == null || g.isEmpty() || phase == null || !GESTURE_PHASES.contains(phase)) {
        throw new ProtocolException("invalid gesture message");
      }
      if (o.has("value")) {
        double v = o.get("value").getAsDouble();
        if (Double.isNaN(v) || v < -1.0001 || v > 1.0001) throw new ProtocolException("gesture value out of range");
      }
    }
    return new Message(type, o.get("seq").getAsLong(), t, o);
  }

  public static String command(String type, Map<String, ?> fields) {
    JsonObject o = new JsonObject();
    o.addProperty("proto", NAME);
    o.addProperty("v", VERSION);
    o.addProperty("type", type);
    if (fields != null) fields.forEach((k, v) -> o.add(k, GSON.toJsonTree(v)));
    return GSON.toJson(o);
  }

  private static String stringOrNull(JsonObject o, String k) {
    JsonElement e = o.get(k);
    return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString() ? e.getAsString() : null;
  }

  private static boolean isInt(JsonElement e) {
    if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) return false;
    double d = e.getAsDouble();
    return d == Math.rint(d);
  }

  /** Drops duplicate and out-of-order messages (seq must strictly increase per process). */
  public static final class SequenceGuard {
    private long last;
    private long rejected;

    public synchronized boolean accept(long seq) {
      if (seq <= last) {
        rejected++;
        return false;
      }
      last = seq;
      return true;
    }

    public synchronized void reset() { last = 0; }
    public synchronized long rejected() { return rejected; }
  }
}
