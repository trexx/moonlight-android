package com.limelight.utils;

import java.util.ArrayList;
import java.util.Iterator;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.DialogInterface.OnCancelListener;
import android.view.View;
import android.widget.TextView;

import com.limelight.R;

/**
 * Progress spinner for blocking operations, shown and updated from any thread.
 *
 * <p>Tracked per activity so they can all be dismissed when it goes away, for the same reason as
 * {@link Dialog}.
 *
 * <p>An {@code AlertDialog} with a spinner view ({@code R.layout.spinner_dialog}) rather than
 * {@code ProgressDialog}, deprecated since API 26. That is the same arrangement ProgressDialog's
 * spinner style drew, built from framework widgets so no support library is needed.
 */
public class SpinnerDialog implements Runnable, OnCancelListener {
    private final String title;
    private final String message;
    private final Activity activity;
    private AlertDialog progress;
    private TextView messageView;
    private final boolean finish;

    private static final ArrayList<SpinnerDialog> rundownDialogs = new ArrayList<>();

    private SpinnerDialog(Activity activity, String title, String message, boolean finish) {
        this.activity = activity;
        this.title = title;
        this.message = message;
        this.progress = null;
        this.finish = finish;
    }

    public static SpinnerDialog displayDialog(Activity activity, String title, String message, boolean finish) {
        SpinnerDialog spinner = new SpinnerDialog(activity, title, message, finish);
        activity.runOnUiThread(spinner);
        return spinner;
    }

    public static void closeDialogs(Activity activity) {
        synchronized (rundownDialogs) {
            Iterator<SpinnerDialog> i = rundownDialogs.iterator();
            while (i.hasNext()) {
                SpinnerDialog dialog = i.next();
                if (dialog.activity == activity) {
                    i.remove();
                    if (dialog.progress.isShowing()) {
                        dialog.progress.dismiss();
                    }
                }
            }
        }
    }

    public void dismiss() {
        // Running again with progress != null will destroy it
        activity.runOnUiThread(this);
    }

    /** Updates the message in place, used to report connection progress as stages complete. */
    public void setMessage(final String message) {
        activity.runOnUiThread(() -> messageView.setText(message));
    }

    /** {@inheritDoc} Shows the dialog on the UI thread. */
    @Override
    public void run() {
        // If we're dying, don't bother doing anything
        if (activity.isFinishing()) {
            return;
        }

        if (progress == null) {
            View body = activity.getLayoutInflater().inflate(R.layout.spinner_dialog, null);
            messageView = body.findViewById(R.id.spinner_message);
            messageView.setText(message);

            progress = new AlertDialog.Builder(activity)
                    .setTitle(title)
                    .setView(body)
                    .setOnCancelListener(this)
                    .create();

            // If we want to finish the activity when this is killed, make it cancellable
            if (finish) {
                progress.setCancelable(true);
                progress.setCanceledOnTouchOutside(false);
            }
            else {
                progress.setCancelable(false);
            }

            synchronized (rundownDialogs) {
                rundownDialogs.add(this);
                progress.show();
            }
        }
        else {
            synchronized (rundownDialogs) {
                if (rundownDialogs.remove(this) && progress.isShowing()) {
                    progress.dismiss();
                }
            }
        }
    }

    /** {@inheritDoc} Ends the activity when the user dismisses a blocking operation. */
    @Override
    public void onCancel(DialogInterface dialog) {
        synchronized (rundownDialogs) {
            rundownDialogs.remove(this);
        }

        // This will only be called if finish was true, so we don't need to check again
        activity.finish();
    }
}
