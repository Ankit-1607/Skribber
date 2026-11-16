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

- **Swipe left / right** with an open palm: next or previous item in the active context (note,
  tab or list entry). Each swipe triggers once, and the return stroke is ignored.
- **Two raised fingers held up or down**: scroll continuously. Scrolling stops as soon as your
  fingers relax, your hand leaves the frame, or the context changes.
- **Pinch tap**: touch thumb and index finger, hold still for about a third of a second, then
  release. Opens the highlighted item in a list, the backlinks panel or the graph, like **Enter**.
  It does nothing in the editor.
- **Pinch and drag**: pinch, hold still briefly, then move your hand to move the graph view. It
  works only in the graph; elsewhere the status bar says it has no effect there.

## Profiles

*Settings › Gestures* has the profiles **Work** (everything on), **Study** (swipes off, so notes
never switch by accident) and **Presentation** (no scrolling, longer pause between swipes). Each
profile shows what it is for, and each gesture shows how to make it. Gestures that the chosen
recognizer (*Camera & engine › Recognizer*) cannot detect are greyed out with the reason; their
settings are kept. *Reset this profile* restores a built-in profile; *Duplicate…* makes your own.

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
