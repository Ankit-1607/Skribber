"""Gesture decision layer: turns noisy per-frame candidates into stable, published events.

No UI action is ever derived from a single raw prediction. Two independent state machines:

Discrete channel (swipes, legacy poses)          Continuous channel (scroll)
    IDLE -> CANDIDATE -> ACTIVE -> COOLDOWN -> IDLE    IDLE -> CANDIDATE -> ACTIVE -> COOLDOWN -> IDLE
             (min_frames      (trigger once;                 (min_frames      (start, throttled
              consistent)      optional repeat)               consistent)      updates, end)

Discrete rules
  * a candidate must pass the gesture's rule: enabled, confidence >= threshold (scaled by
    sensitivity) and margin >= min_margin, for ``min_frames`` consecutive frames;
  * after a trigger the channel is DISARMED until the hand is neutral (speed below
    ``neutral_speed`` for ``neutral_ms``) or leaves the frame -> no repeated navigation;
  * the opposite gesture (e.g. swipe_right after swipe_left) is suppressed for
    ``return_suppress_ms`` so the natural return stroke never fires;
  * short tracking gaps (<= tracking_loss_ms) are tolerated; longer gaps reset the channel.

Continuous rules
  * ``start`` is sent after ``min_frames`` consistent frames, then ``update`` events at most
    ``scroll_update_hz`` times per second and only when the value changed meaningfully;
  * when the candidate disappears (pose released) or the hand is lost, an ``update`` with
    value 0 is sent IMMEDIATELY (visible stop) and ``end`` follows after ``release_grace_ms``
    (pose) / ``tracking_loss_ms`` (hand) unless the gesture resumes - a one-frame dropout no
    longer ends and restarts scrolling. ``pause`` / ``reset`` send ``end`` synchronously. The app
    must never keep scrolling on its own.
  * while scrolling is active, discrete gestures are ignored (one active gesture at a time).
"""

from __future__ import annotations

from dataclasses import dataclass, field
from typing import Optional

from .config import GestureRule, PolicyConfig
from .recognizers.base import CONTINUOUS, DISCRETE, Candidate

IDLE, CANDIDATE, ACTIVE, COOLDOWN = "IDLE", "CANDIDATE", "ACTIVE", "COOLDOWN"

OPPOSITES = {
    "swipe_left": "swipe_right",
    "swipe_right": "swipe_left",
    "next_note": "prev_note",
    "prev_note": "next_note",
    "zoom_in": "zoom_out",
    "zoom_out": "zoom_in",
}


# discrete gestures that are still evaluated while the policy is paused (so a deliberate
# gesture can resume control). Everything else is ignored while paused.
PAUSE_PASSTHROUGH = frozenset({"pause_toggle"})


@dataclass(frozen=True)
class GestureEvent:
    gesture: str
    phase: str  # trigger | start | update | end
    value: float = 0.0
    confidence: float = 0.0
    extra: Optional[dict] = field(default=None, compare=False, hash=False)  # published additively (dx, dy, ...)
    # latency diagnostics: policy_ms = candidate -> publish wait; meta from the recognizer
    policy_ms: int = field(default=0, compare=False, hash=False)
    meta: Optional[dict] = field(default=None, compare=False, hash=False)

    def to_payload(self) -> dict:
        d = {"gesture": self.gesture, "phase": self.phase, "value": round(self.value, 4), "confidence": round(self.confidence, 4)}
        if self.extra:
            for k, v in self.extra.items():
                d.setdefault(k, round(v, 4) if isinstance(v, float) else v)
        return d


class GesturePolicy:
    def __init__(self, cfg: PolicyConfig):
        self.cfg = cfg
        self.paused = False
        self._reset_discrete()
        self._reset_continuous()
        self._armed = True
        self._neutral_since: int | None = None
        self._last_hand_t: int | None = None
        self._suppress: dict[str, int] = {}  # gesture -> suppressed until t
        self._passthrough_until = 0  # cooldown for PAUSE_PASSTHROUGH gestures while paused
        self.triggers = 0

    # ---------------------------------------------------------------- state helpers
    def _reset_discrete(self) -> None:
        self.d_state = IDLE
        self.d_name: str | None = None
        self.d_count = 0
        self.d_last_trigger = 0
        self.d_cooldown_until = 0
        self.d_first_t = 0

    def _reset_continuous(self) -> None:
        self.c_state = IDLE
        self.c_name: str | None = None
        self.c_count = 0
        self.c_last_sent_t = -(10**12)
        self.c_last_value = 0.0
        self.c_last_extra: dict | None = None
        self.c_cooldown_until = 0
        self.c_first_t = 0
        self.c_lost_since: int | None = None

    def rule(self, name: str) -> GestureRule:
        return self.cfg.rules.get(name) or GestureRule()

    def _threshold(self, rule: GestureRule) -> float:
        return min(0.99, max(0.05, rule.min_confidence - (self.cfg.sensitivity - 1.0) * 0.2))

    def _passes(self, c: Candidate) -> bool:
        r = self.rule(c.name)
        return r.enabled and c.confidence >= self._threshold(r) and c.margin >= r.min_margin

    def state(self) -> dict:
        return {"discrete": self.d_state, "continuous": self.c_state, "armed": self._armed, "paused": self.paused}

    # ---------------------------------------------------------------- control
    def pause(self) -> list[GestureEvent]:
        events = self._end_continuous()
        self.paused = True
        self._reset_discrete()
        return events

    def resume(self) -> None:
        self.paused = False
        self._reset_discrete()
        self._armed = True
        self._suppress.clear()
        self._neutral_since = None

    def reset(self) -> list[GestureEvent]:
        """Return to a clean state (configure, shutdown). Clears ALL temporal memory so that,
        e.g., return-stroke suppression from before a settings change cannot leak past it."""
        events = self._end_continuous()
        self._reset_discrete()
        self._armed = True
        self._suppress.clear()
        self._neutral_since = None
        self._last_hand_t = None
        return events

    def _end_continuous(self) -> list[GestureEvent]:
        events = []
        if self.c_state == ACTIVE and self.c_name:
            events.append(GestureEvent(self.c_name, "end", 0.0, 1.0))
        self._reset_continuous()
        return events

    # ---------------------------------------------------------------- main update
    def update(self, t_ms: int, hand_present: bool, candidates: list[Candidate], speed: float = 0.0) -> list[GestureEvent]:
        if self.paused:
            return self._paused_update(t_ms, candidates)
        events: list[GestureEvent] = []

        # ---- tracking state
        if hand_present:
            self._last_hand_t = t_ms
        lost_long = (not hand_present) and (self._last_hand_t is None or t_ms - self._last_hand_t > self.cfg.tracking_loss_ms)

        # ---- continuous channel (immediate stop on hand loss)
        cont = [c for c in candidates if c.kind == CONTINUOUS and self._passes(c)]
        best_c = max(cont, key=lambda c: c.confidence) if cont else None
        events.extend(self._update_continuous(t_ms, hand_present, best_c))

        # ---- re-arm logic for the discrete channel
        if lost_long:
            self._armed = True
            self._neutral_since = None
        elif hand_present:
            if speed <= self.cfg.neutral_speed:
                if self._neutral_since is None:
                    self._neutral_since = t_ms
                if not self._armed and t_ms - self._neutral_since >= self.cfg.neutral_ms:
                    self._armed = True
            else:
                self._neutral_since = None

        # ---- discrete channel
        if self.c_state in (CANDIDATE, ACTIVE):
            # one active gesture at a time: scrolling suppresses swipes
            if self.d_state == CANDIDATE:
                self._reset_discrete()
            return events
        disc = [c for c in candidates if c.kind == DISCRETE and self._passes(c) and t_ms >= self._suppress.get(c.name, 0)]
        best_d = max(disc, key=lambda c: c.confidence) if disc else None
        if not hand_present and not lost_long:
            return events  # tolerate short gap: hold discrete state
        events.extend(self._update_discrete(t_ms, best_d, lost_long))
        return events

    def _paused_update(self, t: int, candidates: list[Candidate]) -> list[GestureEvent]:
        """While paused only deliberate passthrough gestures (pause_toggle) are published."""
        for c in candidates:
            if c.kind == DISCRETE and c.name in PAUSE_PASSTHROUGH and self._passes(c) and t >= self._passthrough_until:
                self._passthrough_until = t + self.rule(c.name).cooldown_ms
                self.triggers += 1
                return [GestureEvent(c.name, "trigger", 0.0, c.confidence, meta=c.meta)]
        return []

    def _held_long_enough(self, rule: GestureRule, count: int, first_t: int, t: int) -> bool:
        """Frame count AND (time-based, frame-rate independent) hold duration."""
        return count >= rule.min_frames and t - first_t >= rule.min_ms

    def _update_continuous(self, t: int, hand_present: bool, cand: Candidate | None) -> list[GestureEvent]:
        out: list[GestureEvent] = []
        if self.c_state == COOLDOWN:
            if t < self.c_cooldown_until:
                return out
            self.c_state = IDLE
        if not hand_present or cand is None:
            if self.c_state == ACTIVE:
                # visible stop NOW (value 0), formal `end` after a short grace so a one-frame
                # tracking dropout or pose flicker does not end + restart the gesture
                if self.c_lost_since is None:
                    self.c_lost_since = t
                    if self.c_last_value != 0.0:
                        self.c_last_value = 0.0
                        self.c_last_sent_t = t
                        out.append(GestureEvent(self.c_name or "scroll", "update", 0.0, 1.0, extra=self.c_last_extra))
                grace = self.cfg.tracking_loss_ms if not hand_present else self.cfg.release_grace_ms
                if t - self.c_lost_since >= grace:
                    name = self.c_name or "scroll"
                    cooldown = self.rule(name).cooldown_ms
                    out.extend(self._end_continuous())
                    self.c_state = COOLDOWN
                    self.c_cooldown_until = t + cooldown
            elif self.c_state == CANDIDATE:
                self._reset_continuous()
            return out
        self.c_lost_since = None
        if self.c_state == ACTIVE and cand.name != self.c_name:
            # a different continuous gesture took over (pose changed): end the current one first
            cooldown = self.rule(self.c_name or "").cooldown_ms
            out.extend(self._end_continuous())
            self.c_state = COOLDOWN
            self.c_cooldown_until = t + cooldown
            return out
        if self.c_state == IDLE or (self.c_state == CANDIDATE and cand.name != self.c_name):
            self.c_state, self.c_name, self.c_count, self.c_first_t = CANDIDATE, cand.name, 1, t
        elif self.c_state == CANDIDATE:
            self.c_count += 1
        if self.c_state == CANDIDATE and self._held_long_enough(self.rule(cand.name), self.c_count, self.c_first_t, t):
            self.c_state = ACTIVE
            self.c_last_sent_t = t
            self.c_last_value = cand.value
            self.c_last_extra = dict(cand.extra) if cand.extra else None
            out.append(GestureEvent(cand.name, "start", cand.value, cand.confidence, extra=cand.extra,
                                    policy_ms=t - self.c_first_t, meta=cand.meta))
            return out
        if self.c_state == ACTIVE:
            interval = 1000.0 / self.cfg.scroll_update_hz
            changed = abs(cand.value - self.c_last_value) >= self.cfg.scroll_min_delta or self._extra_changed(cand.extra)
            to_zero = cand.value == 0.0 and self.c_last_value != 0.0
            if t - self.c_last_sent_t >= interval and (changed or to_zero):
                self.c_last_sent_t = t
                self.c_last_value = cand.value
                self.c_last_extra = dict(cand.extra) if cand.extra else None
                out.append(GestureEvent(cand.name, "update", cand.value, cand.confidence, extra=cand.extra, meta=cand.meta))
        return out

    def _extra_changed(self, extra: dict | None) -> bool:
        if not extra:
            return False
        last = self.c_last_extra or {}
        return any(isinstance(v, (int, float)) and abs(v - last.get(k, 0.0)) >= self.cfg.pan_min_delta for k, v in extra.items())

    def _trigger(self, t: int, cand: Candidate) -> GestureEvent:
        self.d_state = ACTIVE
        self.d_name = cand.name
        self.d_last_trigger = t
        self._armed = False
        self._neutral_since = None
        opposite = OPPOSITES.get(cand.name)
        if opposite:
            self._suppress[opposite] = t + self.cfg.return_suppress_ms
        self.triggers += 1
        return GestureEvent(cand.name, "trigger", 0.0, cand.confidence, extra=cand.extra, policy_ms=t - self.d_first_t, meta=cand.meta)

    def _update_discrete(self, t: int, cand: Candidate | None, lost: bool) -> list[GestureEvent]:
        if lost:
            if self.d_state in (CANDIDATE,):
                self._reset_discrete()
            elif self.d_state == ACTIVE:
                self._enter_cooldown(t)
        if self.d_state == COOLDOWN:
            if t < self.d_cooldown_until:
                return []
            self._reset_discrete()
        if self.d_state == ACTIVE:
            if cand is not None and cand.name == self.d_name:
                r = self.rule(cand.name)
                if r.repeat_ms > 0 and t - self.d_last_trigger >= r.repeat_ms:
                    self.d_last_trigger = t
                    self.triggers += 1
                    return [GestureEvent(cand.name, "trigger", 0.0, cand.confidence, extra=cand.extra, meta=cand.meta)]
                return []
            self._enter_cooldown(t)
            return []
        if cand is None or not self._armed:
            if self.d_state == CANDIDATE:
                self._reset_discrete()
            return []
        if self.d_state == CANDIDATE and cand.name == self.d_name:
            self.d_count += 1
        else:
            self.d_state, self.d_name, self.d_count, self.d_first_t = CANDIDATE, cand.name, 1, t
        if self._held_long_enough(self.rule(cand.name), self.d_count, self.d_first_t, t):
            return [self._trigger(t, cand)]
        return []

    def _enter_cooldown(self, t: int) -> None:
        name = self.d_name or ""
        self.d_state = COOLDOWN
        self.d_cooldown_until = t + self.rule(name).cooldown_ms
