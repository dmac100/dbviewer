package dbviewer;

import java.io.PrintWriter;
import java.io.StringWriter;
import org.eclipse.swt.SWT;
import org.eclipse.swt.dnd.Clipboard;
import org.eclipse.swt.dnd.TextTransfer;
import org.eclipse.swt.dnd.Transfer;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Text;

/**
 * Keeps the application running after an unexpected error: the error is logged and shown in a dialog,
 * from which the user can carry on or quit.
 */
final class CrashDialog {
    /** A failure that repeats this soon after its dialog closed (when repainting, say) is only logged. */
    private static final long QUIET_NANOS = 5_000_000_000L;

    // used on the UI thread only
    private static boolean pending;
    private static String dismissed;
    private static long dismissedAt;

    private CrashDialog() {}

    /** Catches whatever would otherwise end the event loop or a background thread. */
    static void install(Display display) {
        // these also cover the nested event loops of modal dialogs
        display.setRuntimeExceptionHandler(e -> report(display, e));
        display.setErrorHandler(e -> report(display, e));
        Thread.setDefaultUncaughtExceptionHandler((thread, e) -> report(display, e));
    }

    /** Logs a failure and shows it once the current event has finished. Callable from any thread. */
    static void report(Display display, Throwable failure) {
        failure.printStackTrace();
        if (display.isDisposed()) return;
        // opening a window from inside a paint or other native callback is unsafe, so wait
        display.asyncExec(() -> {
            // while one dialog is waiting or open, further failures are only logged
            String key = key(failure);
            if (pending || key.equals(dismissed) && System.nanoTime() - dismissedAt < QUIET_NANOS) return;
            pending = true;
            try {
                show(display, failure);
            } catch (RuntimeException | Error e) {
                e.printStackTrace(); // reporting this one too could go on for ever
            } finally {
                pending = false;
                dismissed = key;
                dismissedAt = System.nanoTime();
            }
        });
    }

    private static String key(Throwable failure) {
        StackTraceElement[] trace = failure.getStackTrace();
        return failure.getClass().getName() + (trace.length > 0 ? " at " + trace[0] : "");
    }

    /** Shows the dialog and returns when it is closed. */
    private static void show(Display display, Throwable failure) {
        if (display.isDisposed()) return;
        Shell parent = display.getActiveShell();
        int style = SWT.DIALOG_TRIM | SWT.APPLICATION_MODAL | SWT.RESIZE;
        Shell shell = parent == null ? new Shell(display, style) : new Shell(parent, style);
        shell.setText("dbviewer error");
        GridLayout layout = new GridLayout(1, false);
        layout.marginWidth = layout.marginHeight = 12;
        layout.verticalSpacing = 8;
        shell.setLayout(layout);

        Label message = new Label(shell, SWT.WRAP);
        message.setText("Something went wrong. dbviewer is still running, but the last action may not have "
                + "finished. If you were saving or deleting rows, re-run the query to check the data.");
        GridData wrap = new GridData(SWT.FILL, SWT.CENTER, true, false);
        wrap.widthHint = 620;
        message.setLayoutData(wrap);

        StringWriter trace = new StringWriter();
        failure.printStackTrace(new PrintWriter(trace, true));
        Text details = new Text(shell, SWT.BORDER | SWT.MULTI | SWT.READ_ONLY | SWT.V_SCROLL | SWT.H_SCROLL);
        details.setText(trace.toString());
        GridData fill = new GridData(SWT.FILL, SWT.FILL, true, true);
        fill.widthHint = 620;
        fill.heightHint = 260;
        details.setLayoutData(fill);

        Composite buttons = new Composite(shell, SWT.NONE);
        buttons.setLayoutData(new GridData(SWT.END, SWT.CENTER, true, false));
        buttons.setLayout(new GridLayout(3, false));
        button(buttons, "Copy details", () -> {
            Clipboard clipboard = new Clipboard(display);
            clipboard.setContents(new Object[] {trace.toString()}, new Transfer[] {TextTransfer.getInstance()});
            clipboard.dispose();
        });
        button(buttons, "Quit", () -> System.exit(1));
        Button carryOn = button(buttons, "Continue", shell::close);
        shell.setDefaultButton(carryOn);

        shell.pack();
        if (parent != null) {
            var p = parent.getBounds();
            var s = shell.getSize();
            shell.setLocation(p.x + (p.width - s.x) / 2, p.y + (p.height - s.y) / 3);
        }
        shell.open();
        carryOn.setFocus();
        while (!shell.isDisposed()) {
            if (!display.readAndDispatch()) display.sleep();
        }
    }

    private static Button button(Composite parent, String text, Runnable action) {
        Button b = new Button(parent, SWT.PUSH);
        b.setText(text);
        b.addListener(SWT.Selection, e -> action.run());
        return b;
    }
}
