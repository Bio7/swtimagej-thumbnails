// SPDX-License-Identifier: EPL-2.0
package ijthumbs;

import java.io.File;
import java.util.List;
import java.util.prefs.Preferences;

import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Shell;

/**
 * Asks which reader opens a file which several readers can read (e.g. a TIFF with ImageJ or
 * Bio-Formats). The last choice for the file type is selected.
 */
final class ReaderDialog {

	private static final String PREF = "OPEN_WITH";

	private ReaderDialog() {
	}

	/** The chosen reader or null (canceled). Called in the UI thread. */
	static ImageReaders.Reader choose(Shell parent, File file, List<ImageReaders.Reader> readers) {
		String type = ImageReaders.fileType(file);
		Preferences prefs = Preferences.userNodeForPackage(ReaderDialog.class);
		String key = PREF + type;
		String last = prefs.get(key, "");
		int[] selected = { 0 };
		for (int i = 0; i < readers.size(); i++) {
			if (readers.get(i).name().equals(last)) {
				selected[0] = i;
			}
		}
		boolean[] ok = { false }, always = { false };
		Shell shell = new Shell(parent, SWT.DIALOG_TRIM | SWT.APPLICATION_MODAL);
		shell.setText("Open with");
		GridLayout layout = new GridLayout(1, false);
		layout.marginWidth = layout.marginHeight = 12;
		shell.setLayout(layout);
		Label l = new Label(shell, SWT.NONE);
		l.setText(file.getName() + (ImageReaders.isGeoTiff(file) ? " (GeoTIFF)" : "") + " can be opened with:");
		for (int i = 0; i < readers.size(); i++) {
			ImageReaders.Reader r = readers.get(i);
			Button b = new Button(shell, SWT.RADIO);
			String d = r.description();
			b.setText(r.name() + (d.isEmpty() ? "" : "  (" + d + ")"));
			b.setSelection(i == selected[0]);
			int index = i;
			b.addListener(SWT.Selection, e -> {
				if (b.getSelection()) {
					selected[0] = index;
				}
			});
			/* A double click on a choice opens the file */
			b.addListener(SWT.MouseDoubleClick, e -> {
				selected[0] = index;
				ok[0] = true;
				shell.close();
			});
			GridData gd = new GridData();
			gd.horizontalIndent = 10;
			b.setLayoutData(gd);
		}
		Button ask = new Button(shell, SWT.CHECK);
		ask.setText("Don't ask again for " + typeName(type) + " files (Open With...)");
		GridData gd = new GridData();
		gd.verticalIndent = 8;
		ask.setLayoutData(gd);
		ask.addListener(SWT.Selection, e -> always[0] = ask.getSelection());
		Composite buttons = buttons(shell);
		Button cancel = button(buttons, "Cancel");
		Button open = button(buttons, "Open");
		cancel.addListener(SWT.Selection, e -> shell.close());
		open.addListener(SWT.Selection, e -> {
			ok[0] = true;
			shell.close();
		});
		shell.setDefaultButton(open);
		show(parent, shell);
		if (!ok[0]) {
			return null;
		}
		ImageReaders.Reader r = readers.get(selected[0]);
		prefs.put(key, r.name());
		if (always[0]) {
			ImageReaders.setPreferred(type, r.name());
		}
		return r;
	}

	/* E.g. "*.tif" or "GeoTIFF (*.tif)" */
	static String typeName(String type) {
		return type.endsWith(".geo") ? "GeoTIFF (*" + type.substring(0, type.length() - 4) + ")" : "*" + type;
	}

	/* A row of buttons of equal width at the right */
	static Composite buttons(Shell shell) {
		Composite c = new Composite(shell, SWT.NONE);
		GridLayout layout = new GridLayout(0, true);
		layout.marginWidth = 0;
		c.setLayout(layout);
		GridData gd = new GridData(SWT.END, SWT.CENTER, true, false);
		gd.verticalIndent = 8;
		c.setLayoutData(gd);
		return c;
	}

	static Button button(Composite buttons, String text) {
		((GridLayout) buttons.getLayout()).numColumns++;
		Button b = new Button(buttons, SWT.PUSH);
		b.setText(text);
		GridData gd = new GridData(SWT.FILL, SWT.CENTER, true, false);
		gd.widthHint = Math.max(90, b.computeSize(SWT.DEFAULT, SWT.DEFAULT).x);
		b.setLayoutData(gd);
		return b;
	}

	/* Shows the modal dialog centered on the parent and waits until it is closed */
	static void show(Shell parent, Shell shell) {
		shell.pack();
		org.eclipse.swt.graphics.Rectangle p = parent.getBounds();
		org.eclipse.swt.graphics.Point s = shell.getSize();
		shell.setLocation(p.x + (p.width - s.x) / 2, p.y + Math.max(0, (p.height - s.y) / 3));
		shell.open();
		Display display = shell.getDisplay();
		while (!shell.isDisposed()) {
			if (!display.readAndDispatch()) {
				display.sleep();
			}
		}
	}
}
