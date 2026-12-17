# Hand gestures

Hand gestures are **optional**. Turn them on with *Hands Free › Detect Hand Gestures*
(`Ctrl+Shift+G`). The camera is used only while they are on, shown by the indicator in the status
bar. Frames are processed on this computer and are never saved or sent anywhere.

## Where gestures act

Gestures act only inside Skrib, and only on the context named in the status bar (*Gestures act
on: …*), such as the note editor or the notes list. They do nothing when Skrib is not the focused
window, while a dialog is open, or while gesture control is paused (`F8`).

Gestures never delete anything, never discard unsaved changes and never confirm dialogs. Every
gesture action has a keyboard equivalent (see [Keyboard shortcuts](help:shortcuts)).

## Basic gestures

- **Swipe left:** move your hand left to right. **Swipe right:** move your hand right to left.
  Start at rest with a relaxed, open hand. Your palm can face whichever way feels natural.
- **Scroll down:** flick your fingertips up and **hold them there**; the note keeps scrolling.
  **Scroll up:** flick them down and hold. Bring your fingers back to stop; this never scrolls the
  other way. Keep your wrist still; any finger or group of fingers works. To scroll again, wait a
  moment with your fingers still, then flick again in either direction; you can pause partway
  back once scrolling stops, and you don't need to take your hand out of view.
  Scrolling also stops when your hand leaves the camera view, when you move or turn your whole
  hand, and when you pause gestures (F8). If *palm, then fist* is turned on, closing all fingers
  into a fist is kept for pausing and doesn't scroll; flick fewer fingers instead.
- **Pinch tap**: touch thumb and index finger, hold still for about a third of a second, then
  release. Opens the highlighted item in a list or backlinks panel, like **Enter**. In the
  editor it accepts the highlighted `[[note]]` suggestion, and otherwise does nothing.
  In the graph it opens the node under the pointer, or the selected node if the pointer is
  over empty space. Release after panning, then make a separate pinch tap.
- **Pinch and drag**: pinch, hold still briefly, then move your hand to move the graph view. It
  works only in the graph; elsewhere the status bar says it has no effect there.

With the **Notes list** focused, the Work profile's side-to-side gestures move the highlight
without opening anything. Scroll moves the list, and pinch tap opens the highlighted note
or expands/collapses the highlighted folder. Click a row once to give the list focus.

## Alternative: Pose controls

If swipes and flicks are hard to catch, go to *Settings*, open *Camera & engine*, and set
*Recognizer* to `pose_controls`. In this mode:

- **Scroll:** hold up your index and middle fingers and keep your hand still briefly. Move your
  whole hand up or down to scroll in that direction. Return to the starting position or lower
  your fingers to stop.
- **Navigate:** hold up just your index finger and keep your hand still briefly. Slide right or
  left to perform the profile's usual swipe action. Lower your finger before the next slide.

Neither movement needs to be fast. Pinch gestures and the optional palm-then-fist still work.

## Profiles

*Settings › Gestures* has the profiles **Work** (everything on), **Study** (swipes off, so notes
never switch by accident) and **Presentation** (no scrolling, longer pause between swipes). Each
profile shows what it is for, and each gesture shows how to make it. Gestures that the chosen
recognizer (*Camera & engine › Recognizer*) cannot detect are greyed out with the reason; their
settings are kept. *Reset this profile* restores a built-in profile; *Duplicate…* makes your own.

You can remap a discrete gesture to **Next editor tab** (focus the editor) or to **Fit to view**,
**Toggle local/global**, or **Center selected node** (focus the graph). These are opt-in mappings;
they do not add new hand motions or change existing profiles.

## Pause and resume by hand (optional)

*Palm, then fist*: hold an open palm still for about a second, then close it into a fist and hold.
This pauses gesture control, and the same movement resumes it. It is **off** by default, because
it can happen by accident while talking. Turn it on in *Settings › Gestures* (the gesture
*Palm, then fist*). `F8` always works.

## Which hand

*Settings › Camera & engine › Controlling hand* chooses the hand that controls Skrib: right, left or
either. Skrib uses your **physical** hand, so it does not matter whether your camera shows a
mirrored image. If your camera driver mirrors the picture and hands are reported the wrong way
round, turn on *Settings › Camera & engine › Camera already mirrors its image*.

## Set-up and practice

*Hands Free › Set up & practice gestures…* walks you through the camera check, hand choice and
sensitivity. *Hands Free › Diagnostics…* (`Ctrl+Shift+D`) shows what the engine sees.
