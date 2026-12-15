package com.limelight.utils;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.GameManager;
import android.app.GameState;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Insets;
import android.os.Build;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;

import com.limelight.Game;
import com.limelight.LimeLog;
import com.limelight.R;
import com.limelight.nvstream.http.ComputerDetails;
import com.limelight.preferences.PreferenceConfiguration;


/**
 * Shared UI behaviour: window insets and the dialogs used from more than one screen.
 *
 * <p>Also carries the notification hooks that tell the system when a stream starts and ends, which
 * is what suppresses interruptions during play.
 */
public class UiHelper {

    private static void setGameModeStatus(Context context, boolean streaming, boolean interruptible) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Game Mode is purely an advisory hint to the OS, so never let a device that ships
            // a missing or partial GameManager take the stream down with it. Meta Quest returns
            // null here, and some OEM builds throw outright.
            try {
                GameManager gameManager = context.getSystemService(GameManager.class);
                if (gameManager == null) {
                    return;
                }

                if (streaming) {
                    gameManager.setGameState(new GameState(false, interruptible ? GameState.MODE_GAMEPLAY_INTERRUPTIBLE : GameState.MODE_GAMEPLAY_UNINTERRUPTIBLE));
                }
                else {
                    gameManager.setGameState(new GameState(false, GameState.MODE_NONE));
                }
            } catch (Throwable t) {
                LimeLog.warning("Unable to set game mode status: " + t.getMessage());
            }
        }
    }

    /** Signals that a stream is being established, so the system can prepare for it. */
    public static void notifyStreamConnecting(Context context) {
        setGameModeStatus(context, true, true);
    }

    /** Signals that a stream is live, which suppresses interruptions during play. */
    public static void notifyStreamConnected(Context context) {
        setGameModeStatus(context, true, false);
    }

    /** Signals that the stream has ended and normal behaviour can resume. */
    public static void notifyStreamEnded(Context context) {
        setGameModeStatus(context, false, false);
    }

    /**
     * Applies the app's window conventions to a newly set content view.
     *
     * <p>Television overscan padding used to be applied here, by measuring the UI mode and pushing
     * padding onto the content view. It is now {@code screen_padding_*} in
     * {@code values-television/dimens.xml}, which the layouts reference directly: a resource
     * qualifier is resolved before the first measure pass rather than after it, so the screen no
     * longer lays out once at the wrong inset and then again at the right one.
     */
    public static void notifyNewRootView(final Activity activity)
    {
        // Set GameState.MODE_NONE initially for all activities
        setGameModeStatus(activity, false, false);

        // Allow this non-streaming activity to layout under notches.
        //
        // We should NOT do this for the Game activity unless
        // the user specifically opts in, because it can obscure
        // parts of the streaming surface.
        activity.getWindow().getAttributes().layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;

        // Draw under the status bar.
        //
        // Using getDecorView() here breaks the translucent status/navigation bar when gestures are disabled
        activity.findViewById(android.R.id.content).setOnApplyWindowInsetsListener((view, windowInsets) -> {
            // Use the tappable insets so we can draw under the status bar in gesture mode
            Insets tappableInsets = windowInsets.getInsets(WindowInsets.Type.tappableElement());
            view.setPadding(tappableInsets.left,
                    tappableInsets.top,
                    tappableInsets.right,
                    0);

            // A phone also made the navigation bar translucent here when it had a bottom inset,
            // through FLAG_TRANSLUCENT_NAVIGATION (deprecated since API 30). Android TV has no
            // navigation bar, so on both supported boxes that inset is zero and the flag was only
            // ever cleared, never set.
            return windowInsets;
        });

        // Lay out edge-to-edge so the insets listener above controls the padding.
        // Replaces SYSTEM_UI_FLAG_LAYOUT_STABLE | SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION.
        layOutUnderSystemBars(activity.getWindow());
    }

    /**
     * Lets the window's content extend under the system bars, leaving insets to the listeners.
     *
     * <p>{@code Window.setDecorFitsSystemWindows()} is API 30 and deprecated from 35, where
     * edge-to-edge is forced on apps that target 35. This app targets 34 on purpose (CLAUDE.md,
     * <i>Target hardware</i>), and at 34 this call is still what decides the layout. Raising
     * targetSdk removes the need for it, and this helper goes with it.
     */
    @SuppressWarnings("deprecation")
    public static void layOutUnderSystemBars(Window window) {
        window.setDecorFitsSystemWindows(false);
    }

    /**
     * Reports that the decoder crashed in the previous session and offers to reset the streaming
     * settings, which is usually what fixes it.
     */
    public static void showDecoderCrashDialog(Activity activity) {
        SharedPreferences prefs = activity.getSharedPreferences("DecoderTombstone", 0);
        int crashCount = prefs.getInt("CrashCount", 0);
        int lastNotifiedCrashCount = prefs.getInt("LastNotifiedCrashCount", 0);

        // Remember the last crash count we notified at, so we don't
        // display the crash dialog every time the app is started until
        // they stream again
        if (crashCount != 0 && crashCount != lastNotifiedCrashCount) {
            // Mark the notification as acknowledged on dismissal
            Runnable markAcknowledged =
                    () -> prefs.edit().putInt("LastNotifiedCrashCount", crashCount).apply();
            if (crashCount % 3 == 0) {
                // At 3 consecutive crashes, we'll forcefully reset their settings
                PreferenceConfiguration.resetStreamingSettings(activity);
                Dialog.displayDialog(activity,
                        activity.getResources().getString(R.string.title_decoding_reset),
                        activity.getResources().getString(R.string.message_decoding_reset),
                        markAcknowledged);
            }
            else {
                Dialog.displayDialog(activity,
                        activity.getResources().getString(R.string.title_decoding_error),
                        activity.getResources().getString(R.string.message_decoding_error),
                        markAcknowledged);
            }
        }
    }

    /** Confirms quitting an app that is already running, since another client may be using it. */
    public static void displayQuitConfirmationDialog(Activity parent, Runnable onYes, Runnable onNo) {
        showConfirmation(parent, null, R.string.applist_quit_confirmation, onYes, onNo);
    }

    /** Confirms removing a host, which also discards its pairing and cached data. */
    public static void displayDeletePcConfirmationDialog(Activity parent, ComputerDetails computer, Runnable onYes, Runnable onNo) {
        showConfirmation(parent, computer.name, R.string.delete_pc_msg, onYes, onNo);
    }

    /**
     * Confirms unpairing from a host.
     *
     * <p>Confirmed for the same reason deleting one is: it cannot be undone from this end. The
     * host forgets this client's certificate, so recovering means walking to the machine and
     * entering a PIN on it. The menu entry also sits next to Delete PC, and this menu is driven
     * with a remote.
     */
    public static void displayUnpairConfirmationDialog(Activity parent, ComputerDetails computer, Runnable onYes, Runnable onNo) {
        showConfirmation(parent, computer.name, R.string.unpair_confirmation, onYes, onNo);
    }

    /**
     * Shows a Yes/No dialog. Either callback may be null; dismissing the dialog with Back runs
     * neither, as it did when each confirmation built its own click listener.
     */
    private static void showConfirmation(Activity parent, String title, int messageRes, Runnable onYes, Runnable onNo) {
        AlertDialog.Builder builder = new AlertDialog.Builder(parent)
                .setMessage(messageRes)
                .setPositiveButton(R.string.yes, (dialog, which) -> runIfSet(onYes))
                .setNegativeButton(R.string.no, (dialog, which) -> runIfSet(onNo));
        if (title != null) {
            builder.setTitle(title);
        }
        builder.show();
    }

    private static void runIfSet(Runnable action) {
        if (action != null) {
            action.run();
        }
    }
}
