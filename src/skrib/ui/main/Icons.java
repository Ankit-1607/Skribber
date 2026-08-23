package skrib.ui.main;

import javafx.scene.Node;
import javafx.scene.layout.Region;

/**
 * Small monochrome icons drawn from SVG path data (no icon font or image dependency). They are
 * coloured by CSS ({@code .icon} uses {@code -fx-background-color}), so themes recolour them, and
 * they are always paired with visible text or an accessible label - never colour-only.
 */
public final class Icons {
  private Icons() {}

  public static final String PLUS = "M11 4h2v7h7v2h-7v7h-2v-7H4v-2h7z";
  public static final String FOLDER = "M3 5h6l2 2h10v12H3zM5 9v8h14V9z";
  public static final String FOLDER_OPEN = "M3 5h6l2 2h8v3h3l-3 9H3zm2 4v6.6L7 11h10V9H5z";
  public static final String SEARCH = "M10 3a7 7 0 0 1 5.6 11.2l5.1 5.1-1.4 1.4-5.1-5.1A7 7 0 1 1 10 3zm0 2a5 5 0 1 0 0 10 5 5 0 0 0 0-10z";
  public static final String GRAPH = "M6 3a3 3 0 0 1 1.3 5.7l2.2 4.4A3 3 0 0 1 14 13.6l2.9-2.4a3 3 0 1 1 1.3 1.5l-2.9 2.4a3 3 0 1 1-5.8-.1L7.3 10.6A3 3 0 1 1 6 3z";
  public static final String HAND = "M8 3h1.5v8H11V2h1.5v9H14V3.5h1.5V12h1V6.5H18V14c0 4-2.5 7-6 7s-6-2-7-5l-2-4 1.2-.8L7 14V4.5H8z";
  public static final String HELP = "M12 2a10 10 0 1 1 0 20 10 10 0 0 1 0-20zm0 2a8 8 0 1 0 0 16 8 8 0 0 0 0-16zm-1 11h2v2h-2zm1-9a3.5 3.5 0 0 1 2 6.4c-.7.5-1 .9-1 1.6v.5h-2V14c0-1.4.7-2.2 1.5-2.8A1.5 1.5 0 1 0 10.5 9h-2A3.5 3.5 0 0 1 12 6z";
  public static final String COMMAND = "M4 5h16v14H4zm2 2v10h12V7zm1.3 2.7 1.4-1.4L12.4 12l-3.7 3.7-1.4-1.4 2.3-2.3zM12 14h5v2h-5z";
  public static final String NOTE = "M6 2h9l5 5v15H6zm2 2v16h10V8h-4V4zm2 8h6v2h-6zm0 4h6v2h-6z";
  public static final String CLOSE = "M6.4 5 12 10.6 17.6 5 19 6.4 13.4 12l5.6 5.6-1.4 1.4-5.6-5.6L6.4 19 5 17.6 10.6 12 5 6.4z";
  public static final String WARNING = "M12 2 1 21h22zm0 4.5L19.5 19h-15zM11 10h2v5h-2zm0 6h2v2h-2z";
  public static final String PAUSE = "M7 5h3v14H7zm7 0h3v14h-3z";
  public static final String LINK = "M10.6 13.4a1 1 0 0 0 1.4 0l4-4a2.8 2.8 0 0 0-4-4l-1 1 1.4 1.4 1-1a.8.8 0 0 1 1.2 1.2l-4 4a1 1 0 0 0 0 1.4zM13.4 10.6a1 1 0 0 0-1.4 0l-4 4a2.8 2.8 0 0 0 4 4l1-1-1.4-1.4-1 1a.8.8 0 0 1-1.2-1.2l4-4a1 1 0 0 0 0-1.4z";

  /** A CSS-coloured icon node of the given size (logical pixels, scales with the UI). */
  public static Node icon(String svgPath, double size) {
    Region r = new Region();
    r.getStyleClass().add("icon");
    r.setStyle("-fx-shape: \"" + svgPath + "\";");
    r.setMinSize(size, size);
    r.setPrefSize(size, size);
    r.setMaxSize(size, size);
    r.setFocusTraversable(false);
    r.setMouseTransparent(true);
    return r;
  }
}
