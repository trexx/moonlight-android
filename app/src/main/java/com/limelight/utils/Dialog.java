package com.limelight.utils;

import java.util.ArrayList;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.widget.Button;

import com.limelight.R;

/**
 * Shows alert dialogs safely from any thread.
 *
 * <p>Dialogs are tracked in a list so they can all be dismissed when an activity goes away —
 * showing one against a finished activity crashes, and connection callbacks arrive on their own
 * threads with no knowledge of the activity's state.
 */
public class Dialog implements Runnable {
    private final String title;
    private final String message;
    private final Activity activity;
    private final boolean cancelable;
    private final Runnable runOnDismiss;

    private AlertDialog alert;

    private static final ArrayList<Dialog> rundownDialogs = new ArrayList<>();

    private Dialog(Activity activity, String title, String message, boolean cancelable, Runnable runOnDismiss)
    {
        this.activity = activity;
        this.title = title;
        this.message = message;
        this.cancelable = cancelable;
        this.runOnDismiss = runOnDismiss;
    }

    /** Dismisses every dialog this class is showing, e.g. when the activity is going away. */
    public static void closeDialogs()
    {
        synchronized (rundownDialogs) {
            for (Dialog d : rundownDialogs) {
                if (d.alert.isShowing()) {
                    d.alert.dismiss();
                }
            }

            rundownDialogs.clear();
        }
    }

    public static void displayDialog(final Activity activity, String title, String message, final boolean endAfterDismiss)
    {
        activity.runOnUiThread(new Dialog(activity, title, message, true, new Runnable() {
            @Override
            public void run() {
                if (endAfterDismiss) {
                    activity.finish();
                }
            }
        }));
    }

    public static void displayDialog(Activity activity, String title, String message, Runnable runOnDismiss)
    {
        activity.runOnUiThread(new Dialog(activity, title, message, true, runOnDismiss));
    }

    /**
     * Shows a message that only OK closes, for something the user has to keep reading while the app goes
     * on: the PIN to pair with. Back would look as if it cancelled the pairing, and the PIN would be gone.
     */
    public static void displayPersistentDialog(Activity activity, String title, String message)
    {
        activity.runOnUiThread(new Dialog(activity, title, message, false, () -> { }));
    }

    private void onClosedByUser() {
        synchronized (rundownDialogs) {
            rundownDialogs.remove(this);
            alert.dismiss();
        }

        runOnDismiss.run();
    }

    /** {@inheritDoc} Shows the dialog on the UI thread. */
    @Override
    public void run() {
        // If we're dying, don't bother creating a dialog
        if (activity.isFinishing())
            return;

        alert = new AlertDialog.Builder(activity).create();

        alert.setTitle(title);
        alert.setMessage(message);

        // Back does what OK does, as that is the only way on. So does B on a pad, which Android turns
        // into Back when nothing else wants it. Left to the framework, because on Android 13 and later
        // Back does not come as a key in the activities that opt in to that.
        alert.setCancelable(cancelable);
        alert.setCanceledOnTouchOutside(false);
        alert.setOnCancelListener(dialog -> onClosedByUser());

        alert.setButton(AlertDialog.BUTTON_POSITIVE, activity.getResources().getText(android.R.string.ok),
                (dialog, which) -> onClosedByUser());
        alert.setOnShowListener(new DialogInterface.OnShowListener(){

            @Override
            public void onShow(DialogInterface dialog) {
                // Set focus to the OK button by default
                Button button = alert.getButton(AlertDialog.BUTTON_POSITIVE);
                button.setFocusable(true);
                button.setFocusableInTouchMode(true);
                button.requestFocus();
            }
        });

        synchronized (rundownDialogs) {
            rundownDialogs.add(this);
            alert.show();
        }
    }

}
