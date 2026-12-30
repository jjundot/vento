// SPDX-License-Identifier: MIT

package net.pgaskin.remotedesktop.control.input;

/** Direct desktop gestures, with the existing relative touchpad as a per-gesture fallback. */
public final class DesktopTouch implements TouchRouter.Listener {
    public interface Target {
        boolean isDirect();
        default boolean movesPointer() { return false; }
        default void movePointer(float dx, float dy) {}
        boolean tapControl(float x, float y);
        default void desktopTapped() {}
        boolean pointAt(float x, float y, boolean clampToDesktop);
        void transform(float oldX, float oldY, float x, float y, float scaleFactor);
    }

    private final GestureRecognizer touchpad;
    private final MouseSink buttons;
    private final Config cfg;
    private final WheelSteps wheel;
    private final Target target;
    private final Scheduler scheduler;
    private final float slop;
    private final int longPressMs;

    private int count;
    private boolean direct, pointerMotion;
    private float lastX, lastY;
    private int first, second, third;
    private float startX, startY, x, y, secondX, secondY;
    private float midX, midY, span;
    private float thirdX, thirdY;
    private float multiStartX, multiStartY, secondStartX, secondStartY;
    private enum TwoFingerMode { UNDECIDED, PAN, PINCH }
    private TwoFingerMode twoFingerMode = TwoFingerMode.UNDECIDED;
    private boolean multi, blocked, moved, rightClicked;
    private boolean threeFingerScroll, scrollStarted;
    private int held;
    private final Runnable longPress = this::rightClick;

    public DesktopTouch(Config cfg, GestureRecognizer touchpad, MouseSink buttons, Target target,
                        Scheduler scheduler, float slop, int longPressMs) {
        this.touchpad = touchpad;
        this.buttons = buttons;
        this.cfg = cfg;
        this.wheel = new WheelSteps(buttons);
        this.target = target;
        touchpad.setOnDesktopTap(target::desktopTapped);
        this.scheduler = scheduler;
        this.slop = slop;
        this.longPressMs = longPressMs;
    }

    @Override
    public void touchBegan(int id, float x, float y, long t) {
        if (++count == 1) {
            pointerMotion = target.movesPointer();
            direct = pointerMotion || target.isDirect();
            if (direct) {
                touchpad.cancelAll(t);
                first = id;
                lastX = startX = this.x = x;
                lastY = startY = this.y = y;
                if (longPressMs > 0) {
                    scheduler.postDelayed(longPress, longPressMs);
                }
            }
        } else if (direct) {
            scheduler.removeCallbacks(longPress);
            final boolean canTap = !multi && held == 0 && !moved;
            releaseButton();
            if (count == 2 && !multi) {
                second = id;
                multiStartX = this.x;
                multiStartY = this.y;
                secondStartX = secondX = x;
                secondStartY = secondY = y;
                midX = (this.x + x) / 2;
                midY = (this.y + y) / 2;
                span = distance(this.x - x, this.y - y);
                multi = true;
                moved = !canTap;
            } else if (count == 3 && !blocked) {
                third = id;
                thirdX = x;
                thirdY = y;
                midX = (this.x + secondX + thirdX) / 3f;
                midY = (this.y + secondY + thirdY) / 3f;
                threeFingerScroll = true;
                moved = true;
            } else {
                blocked = true;
            }
        }
        if (!direct) {
            touchpad.touchBegan(id, x, y, t);
        }
    }

    @Override
    public void touchMoved(int id, float prevX, float prevY, float x, float y, long t) {
        if (!direct) {
            touchpad.touchMoved(id, prevX, prevY, x, y, t);
        } else if (id == first) {
            this.x = x;
            this.y = y;
        } else if (id == second) {
            secondX = x;
            secondY = y;
        } else if (threeFingerScroll && id == third) {
            thirdX = x;
            thirdY = y;
        }
    }

    @Override
    public void touchMoveFinished() {
        if (!direct || blocked) {
            return;
        }
        if (threeFingerScroll) {
            final float nextX = (x + secondX + thirdX) / 3f;
            final float nextY = (y + secondY + thirdY) / 3f;
            final float dx = nextX - midX, dy = nextY - midY;
            if (scrollStarted || distance(dx, dy) >= slop) {
                scrollStarted = true;
                final float sign = cfg.naturalScrolling ? -1f : 1f;
                wheel.add(dx * sign, dy * sign, Math.max(1f, cfg.wheelStepPx));
                midX = nextX;
                midY = nextY;
            }
        } else if (count == 2) {
            final float nextX = (x + secondX) / 2;
            final float nextY = (y + secondY) / 2;
            final float nextSpan = distance(x - secondX, y - secondY);
            if (twoFingerMode == TwoFingerMode.UNDECIDED) {
                final float travel = distance(nextX - midX, nextY - midY);
                final float spanChange = Math.abs(nextSpan - span);
                // Compare midpoint travel with how far each finger would move
                // during a symmetric pinch. Lock the first deliberate gesture.
                if (travel >= slop && travel > spanChange / 2f) {
                    twoFingerMode = TwoFingerMode.PAN;
                } else if (spanChange >= slop) {
                    twoFingerMode = TwoFingerMode.PINCH;
                }
            }
            moved |= distance(x - multiStartX, y - multiStartY) >= slop
                    || distance(secondX - secondStartX, secondY - secondStartY) >= slop;
            if (twoFingerMode != TwoFingerMode.UNDECIDED) {
                final boolean pinching = twoFingerMode == TwoFingerMode.PINCH;
                final float factor = pinching ? Math.max(slop, nextSpan) / Math.max(slop, span) : 1f;
                target.transform(midX, midY, nextX, nextY, factor);
                midX = nextX;
                midY = nextY;
                if (pinching) {
                    span = nextSpan;
                }
            }
        } else if (count == 1 && multi) {
            moved |= distance(x - multiStartX, y - multiStartY) >= slop
                    || distance(secondX - secondStartX, secondY - secondStartY) >= slop;
        } else if (count == 1) {
            if (!moved && distance(x - startX, y - startY) >= slop) {
                moved = true;
                scheduler.removeCallbacks(longPress);
                if (!pointerMotion && held == 0 && target.pointAt(startX, startY, false)) {
                    hold(Button.LEFT);
                }
            }
            if (moved) {
                moveOneFinger(x, y);
            }
        }
    }

    @Override
    public void touchEnded(int id, float prevX, float prevY, float x, float y, long t) {
        if (count == 0) {
            return;
        }
        count--;
        if (!direct) {
            touchpad.touchEnded(id, prevX, prevY, x, y, t);
        } else if (threeFingerScroll && count > 0) {
            // Keep the remaining fingers from starting a pan or a click.
            blocked = true;
        } else if (count == 0) {
            scheduler.removeCallbacks(longPress);
            if (!blocked && !multi && moved) {
                moveOneFinger(x, y);
            }
            if (held != 0) {
                releaseButton();
            } else if (!rightClicked && !blocked && !moved && twoFingerMode == TwoFingerMode.UNDECIDED) {
                if (multi) {
                    if (!pointerMotion) {
                        clickAt(Button.RIGHT, midX, midY);
                    }
                } else if (distance(x - startX, y - startY) < slop
                        && (pointerMotion || !target.tapControl(startX, startY))) {
                    clickAt(Button.LEFT, startX, startY);
                    target.desktopTapped();
                }
            }
            reset();
        }
    }

    @Override
    public void touchCancelled(long t) {
        scheduler.removeCallbacks(longPress);
        releaseButton();
        touchpad.touchCancelled(t);
        reset();
    }

    private void moveOneFinger(float x, float y) {
        if (pointerMotion) {
            if (x != lastX || y != lastY) {
                target.movePointer(x - lastX, y - lastY);
                lastX = x;
                lastY = y;
            }
        } else if (held != 0) {
            target.pointAt(x, y, true);
        }
    }

    private void rightClick() {
        if (count == 1 && target.pointAt(startX, startY, false)) {
            hold(Button.RIGHT);
            if (pointerMotion) {
                releaseButton();
                rightClicked = true;
            }
        }
    }

    private void clickAt(Button button, float x, float y) {
        if (target.pointAt(x, y, false)) {
            hold(button);
            releaseButton();
        }
    }

    private void hold(Button button) {
        held = button.mask();
        buttons.mouseDown(held);
    }

    private void releaseButton() {
        if (held != 0) {
            buttons.mouseUp(held);
            held = 0;
        }
    }

    private void reset() {
        count = 0;
        direct = multi = blocked = moved = rightClicked = false;
        threeFingerScroll = scrollStarted = false;
        twoFingerMode = TwoFingerMode.UNDECIDED;
        wheel.reset();
    }

    private static float distance(float dx, float dy) {
        return (float) Math.hypot(dx, dy);
    }
}
