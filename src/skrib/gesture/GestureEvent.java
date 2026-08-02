package skrib.gesture;

/** A stabilised gesture event from any input provider (camera worker, simulation, ...). */
public record GestureEvent(String gesture, Phase phase, double value, double confidence) {
  public enum Phase { TRIGGER, START, UPDATE, END }

  public static Phase phaseOf(String s) {
    return switch (s) {
      case "trigger" -> Phase.TRIGGER;
      case "start" -> Phase.START;
      case "update" -> Phase.UPDATE;
      case "end" -> Phase.END;
      default -> throw new IllegalArgumentException("unknown phase " + s);
    };
  }
}
