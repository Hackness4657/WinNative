package com.winlator.cmod.runtime.display.wayland;

import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.Log;
import android.view.KeyEvent;
import android.view.SurfaceView;
import android.view.View;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;

/**
 * Soft-keyboard text for the Wayland guest (zwp_text_input_v3). Keys still travel the wl_keyboard
 * path; this adds an {@link InputConnection} on the compositor's SurfaceView while a program accepts
 * IME text, so committed and composing text reaches the guest as text. The keyboard is shown only
 * when the program also reports a caret rectangle and no hardware keyboard is attached, and hidden
 * again when text input ends unless the user opened it with the app's own toggle.
 */
public final class WaylandTextInput implements WaylandCompositor.TextInputListener {
    private static final String TAG = "WaylandTextInput";

    /** The compositor's SurfaceView, able to host the soft keyboard's InputConnection. */
    public static final class SurfaceInputView extends SurfaceView {
        private WaylandTextInput owner;

        public SurfaceInputView(Context context) { super(context); }

        @Override public boolean onCheckIsTextEditor() { return owner != null && owner.textMode(); }

        @Override
        public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
            if (owner == null || !owner.textMode()) return null; // key-event mode, as on X11
            outAttrs.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
            outAttrs.imeOptions = EditorInfo.IME_ACTION_NONE | EditorInfo.IME_FLAG_NO_FULLSCREEN
                    | EditorInfo.IME_FLAG_NO_EXTRACT_UI;
            outAttrs.initialSelStart = 0;
            outAttrs.initialSelEnd = 0;
            return owner.new GuestInputConnection(this);
        }
    }

    private final Activity activity;
    private final SurfaceInputView view;
    private final InputMethodManager imm;
    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean textActive;        // a program accepts IME text
    private boolean caretKnown;        // it reported a caret rectangle
    private boolean autoShown;         // we opened the keyboard ourselves
    private boolean userForced;        // the app's keyboard toggle opened it
    private View focusBefore;          // who had focus before we took it for the IME
    private java.util.function.Consumer<String> fallbackTextDeliverer;

    public WaylandTextInput(Activity activity, SurfaceInputView view) {
        this.activity = activity;
        this.view = view;
        this.imm = (InputMethodManager) activity.getSystemService(Context.INPUT_METHOD_SERVICE);
        view.owner = this;
        // Not focusable until we need the IME: a focused SurfaceView would take joystick/D-pad
        // motion away from InputControlsView (the framework focus-routes motion events).
        view.setFocusable(false);
        view.setFocusableInTouchMode(false);
    }

    public boolean isTextActive() { return textActive; }

    public void setFallbackTextDeliverer(java.util.function.Consumer<String> deliverer) {
        this.fallbackTextDeliverer = deliverer;
    }

    /** IME text mode: active when a program has both enabled text input AND placed a caret, OR
     *  whenever the user explicitly toggled the soft keyboard (even if the game turned off
     *  zwp_text_input_v3, e.g. FF14's English indicator, so non-ASCII can fall back to paste). */
    boolean textMode() { return userForced || (textActive && caretKnown); }

    public void start() { WaylandCompositor.setTextInputListener(this); }

    public void stop() { WaylandCompositor.setTextInputListener(null); }

    /** The user pressed the app's keyboard toggle: mirror its state and stop auto-hiding. */
    public void onUserToggledKeyboard() {
        userForced = !userForced;
        autoShown = false;
        if (userForced && textMode()) {
            if (!view.hasFocus()) takeFocus();
            if (imm != null) {
                imm.restartInput(view);
                imm.showSoftInput(view, 0);
            }
        } else if (!userForced && !autoShown) {
            giveFocusBack();
            if (imm != null) imm.restartInput(view);
        }
    }

    private boolean hardwareKeyboardPresent() {
        Configuration c = activity.getResources().getConfiguration();
        return c.keyboard == Configuration.KEYBOARD_QWERTY
                && c.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO;
    }

    private void takeFocus() {
        View cur = activity.getCurrentFocus();
        if (cur != view) focusBefore = cur;
        view.setFocusable(true);
        view.setFocusableInTouchMode(true);
        view.requestFocus();
    }

    private void giveFocusBack() {
        view.setFocusable(false);
        view.setFocusableInTouchMode(false);
        if (focusBefore != null && focusBefore.isAttachedToWindow()) focusBefore.requestFocus();
        focusBefore = null;
    }

    @Override
    public void onTextInput(boolean enabled, String program, int x, int y, int w, int h) {
        main.post(() -> {
            boolean wasTextMode = textMode();
            textActive = enabled;
            caretKnown = enabled && w > 0 && h > 0;
            if (textMode() && !wasTextMode) {
                resetComposingState();
                if (!autoShown && !userForced && !hardwareKeyboardPresent()) {
                    takeFocus();
                    if (imm != null && imm.showSoftInput(view, 0)) autoShown = true;
                    Log.i(TAG, "keyboard shown for " + program);
                } else if (userForced) {
                    takeFocus();                       /* the user's keyboard switches to text mode */
                }
                if (imm != null) imm.restartInput(view);
            } else if (!textMode() && wasTextMode) {
                resetComposingState();
                if (autoShown) {
                    if (imm != null) imm.hideSoftInputFromWindow(view.getWindowToken(), 0);
                    autoShown = false;
                    Log.i(TAG, "keyboard hidden");
                }
                giveFocusBack();                       /* back to key mode for whoever had focus */
                if (imm != null) imm.restartInput(view);
            }
        });
    }

    private String liveEchoedComposing = "";
    private String bufferedPhoneticComposing;

    private void resetComposingState() {
        liveEchoedComposing = "";
        bufferedPhoneticComposing = null;
    }

    private void deliverToGuest(String text) {
        if (text == null || text.isEmpty()) return;
        if (textActive) {
            WaylandCompositor.textInputCommit(text);
        } else if (fallbackTextDeliverer != null) {
            fallbackTextDeliverer.accept(text);
        } else {
            WaylandCompositor.textInputCommit(text);
        }
    }

    private static boolean isPhoneticComposingChar(char ch) {
        return (ch >= 0x3105 && ch <= 0x312F)
                || (ch >= 0x31A0 && ch <= 0x31BF)
                || ch == 0x02D9 || ch == 0x02CA || ch == 0x02C7 || ch == 0x02CB
                || (ch >= 0x1100 && ch <= 0x11FF)
                || (ch >= 0x3130 && ch <= 0x318F);
    }

    private static int firstPhoneticIndex(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (isPhoneticComposingChar(s.charAt(i))) return i;
        }
        return -1;
    }

    private static int commonPrefixLength(String a, String b) {
        int max = Math.min(a.length(), b.length());
        int i = 0;
        while (i < max && a.charAt(i) == b.charAt(i)) i++;
        if (i > 0 && i < a.length() && Character.isLowSurrogate(a.charAt(i))) i--;
        return i;
    }

    private static int codePointCount(String s, int start, int end) {
        return start >= end ? 0 : Character.codePointCount(s, start, end);
    }

    /** What the IME types goes to the guest as text; keys it sends go the wl_keyboard way. */
    final class GuestInputConnection extends BaseInputConnection {
        GuestInputConnection(View target) {
            super(target, true);
            resetComposingState();
        }

        private void applyLiveDiff(String prev, String next) {
            int common = commonPrefixLength(prev, next);
            int deleteCount = codePointCount(prev, common, prev.length());
            String toAppend = next.substring(common);
            if (deleteCount > 0) {
                WaylandCompositor.textInputDelete(deleteCount, 0);
            }
            if (!toAppend.isEmpty()) {
                deliverToGuest(toAppend);
            }
        }

        @Override
        public boolean commitText(CharSequence text, int newCursorPosition) {
            String str = text == null ? "" : text.toString();
            bufferedPhoneticComposing = null;
            if (!liveEchoedComposing.isEmpty()) {
                String prev = liveEchoedComposing;
                liveEchoedComposing = "";
                if (str.isEmpty()) {
                    WaylandCompositor.textInputDelete(codePointCount(prev, 0, prev.length()), 0);
                } else {
                    applyLiveDiff(prev, str);
                }
            } else if (!str.isEmpty()) {
                deliverToGuest(str);
            } else if (textActive) {
                WaylandCompositor.textInputPreedit("", 0);
            }
            return true;
        }

        @Override
        public boolean setComposingText(CharSequence text, int newCursorPosition) {
            String str = text == null ? "" : text.toString();
            if (str.isEmpty()) {
                if (bufferedPhoneticComposing != null) {
                    bufferedPhoneticComposing = null;
                    if (textActive) WaylandCompositor.textInputPreedit("", 0);
                }
                if (!liveEchoedComposing.isEmpty()) {
                    int deleteCount = codePointCount(liveEchoedComposing, 0, liveEchoedComposing.length());
                    liveEchoedComposing = "";
                    WaylandCompositor.textInputDelete(deleteCount, 0);
                }
                return true;
            }
            int phoneticAt = firstPhoneticIndex(str);
            String stablePrefix = phoneticAt < 0 ? str : str.substring(0, phoneticAt);
            String phoneticTail = phoneticAt < 0 ? null : str.substring(phoneticAt);
            applyLiveDiff(liveEchoedComposing, stablePrefix);
            liveEchoedComposing = stablePrefix;
            bufferedPhoneticComposing = phoneticTail;
            if (textActive) {
                WaylandCompositor.textInputPreedit(phoneticTail != null ? phoneticTail : "", -1);
            }
            return true;
        }

        @Override
        public boolean setComposingRegion(int start, int end) { return true; }

        @Override
        public boolean finishComposingText() {
            // Non-phonetic composing text was already live-echoed; clear any unfinished phonetic tail.
            liveEchoedComposing = "";
            boolean hadPhonetic = bufferedPhoneticComposing != null;
            bufferedPhoneticComposing = null;
            if (hadPhonetic && textActive) {
                WaylandCompositor.textInputPreedit("", 0);
            }
            return true;
        }

        @Override
        public boolean deleteSurroundingText(int beforeLength, int afterLength) {
            bufferedPhoneticComposing = null;
            int before = Math.max(0, Math.min(beforeLength, 64));
            int after = Math.max(0, Math.min(afterLength, 64));
            if (before > 0 && !liveEchoedComposing.isEmpty()) {
                int cpTotal = codePointCount(liveEchoedComposing, 0, liveEchoedComposing.length());
                liveEchoedComposing =
                        before >= cpTotal
                                ? ""
                                : liveEchoedComposing.substring(
                                        0,
                                        Character.offsetByCodePoints(
                                                liveEchoedComposing, liveEchoedComposing.length(), -before));
            }
            WaylandCompositor.textInputDelete(before, after);
            return true;
        }

        @Override
        public boolean deleteSurroundingTextInCodePoints(int beforeLength, int afterLength) {
            return deleteSurroundingText(beforeLength, afterLength);
        }

        @Override
        public boolean sendKeyEvent(KeyEvent event) {
            if (event != null && event.getAction() == KeyEvent.ACTION_DOWN) {
                int code = event.getKeyCode();
                if (code == KeyEvent.KEYCODE_DEL) {
                    if (bufferedPhoneticComposing != null && !bufferedPhoneticComposing.isEmpty()) {
                        bufferedPhoneticComposing = null;
                    } else if (!liveEchoedComposing.isEmpty()) {
                        int newEnd = Character.offsetByCodePoints(
                                liveEchoedComposing, liveEchoedComposing.length(), -1);
                        liveEchoedComposing = liveEchoedComposing.substring(0, newEnd);
                    }
                } else if (code == KeyEvent.KEYCODE_ENTER
                        || code == KeyEvent.KEYCODE_NUMPAD_ENTER
                        || code == KeyEvent.KEYCODE_SPACE
                        || code == KeyEvent.KEYCODE_TAB
                        || code == KeyEvent.KEYCODE_ESCAPE
                        || code == KeyEvent.KEYCODE_DPAD_LEFT
                        || code == KeyEvent.KEYCODE_DPAD_RIGHT
                        || code == KeyEvent.KEYCODE_DPAD_UP
                        || code == KeyEvent.KEYCODE_DPAD_DOWN) {
                    resetComposingState();
                }
            }
            return activity.dispatchKeyEvent(event);
        }

        @Override
        public boolean performEditorAction(int actionCode) {
            resetComposingState();
            long t = System.currentTimeMillis();
            activity.dispatchKeyEvent(new KeyEvent(t, t, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0));
            activity.dispatchKeyEvent(new KeyEvent(t, t, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER, 0));
            return true;
        }

        @Override
        public CharSequence getTextBeforeCursor(int n, int flags) { return ""; }

        @Override
        public CharSequence getTextAfterCursor(int n, int flags) { return ""; }

        @Override
        public CharSequence getSelectedText(int flags) { return null; }
    }
}
