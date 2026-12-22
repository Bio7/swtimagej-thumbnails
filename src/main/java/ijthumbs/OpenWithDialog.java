// SPDX-License-Identifier: EPL-2.0
package ijthumbs;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Combo;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Shell;

/**
 * The reader which opens (double click) and previews each file type: "Ask" shows a dialog if
 * several readers can read the file. A reader which is not installed or cannot read the file is
 * not used.
 */
final class OpenWithDialog {

	private static final String ASK = "Ask";

	/* The file types (label, the extensions of the preferences) */
	private static final String[][] TYPES = { { "TIFF (*.tif, *.tiff)", ".tif .tiff" }, { "GeoTIFF (*.tif, *.tiff with georeferencing)", ".tif.geo .tiff.geo" },
			{ "FITS (*.fits, *.fit, *.fts)", ".fits .fit .fts" }, { "Slides (*.svs, *.ndpi)", ".svs .ndpi" }, { "DICOM (*.dcm)", ".dcm" },
			{ "JPEG (*.jpg, *.jpeg)", ".jpg .jpeg" }, { "PNG (*.png)", ".png" }, { "GIF (*.gif)", ".gif" }, { "BMP (*.bmp)", ".bmp" },
			{ "JPEG 2000 (*.jp2)", ".jp2" }, { "NetCDF (*.nc)", ".nc" }, { "HDF5 (*.h5)", ".h5" } };

	private OpenWithDialog() {
	}

	static void open(Shell parent) {
		Shell shell = new Shell(parent, SWT.DIALOG_TRIM | SWT.APPLICATION_MODAL);
		shell.setText("Open Images With");
		GridLayout layout = new GridLayout(1, false);
		layout.marginWidth = layout.marginHeight = 12;
		shell.setLayout(layout);
		Label info = new Label(shell, SWT.WRAP);
		info.setText("The reader which opens an image (double click) and creates its thumbnail.\n"
				+ "\"Ask\": a dialog asks which reader opens the file if several readers can read it.\n"
				+ "A reader which is not installed or cannot read the file is not used (the dialog asks).");
		Composite c = new Composite(shell, SWT.NONE);
		c.setLayout(new GridLayout(2, false));
		c.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
		List<String[]> rows = new ArrayList<String[]>(Arrays.asList(TYPES));
		/* Further file types of the dialog ("Don't ask again") */
		try {
			for (String key : ImageReaders.preferences().keys()) {
				boolean known = false;
				for (String[] t : TYPES) {
					known |= Arrays.asList(t[1].split(" ")).contains(key);
				}
				if (!known) {
					rows.add(new String[] { "*" + key, key });
				}
			}
		} catch (Exception e) {
			/* Only the known types */
		}
		List<String> names = new ArrayList<String>();
		names.add(ASK);
		names.addAll(ImageReaders.readerNames());
		String[] choices = names.toArray(new String[0]);
		Map<String, Combo> combos = new LinkedHashMap<String, Combo>();
		for (String[] t : rows) {
			Label l = new Label(c, SWT.NONE);
			l.setText(t[0] + ":");
			Combo combo = new Combo(c, SWT.READ_ONLY);
			combo.setItems(choices);
			int i = names.indexOf(ImageReaders.getPreferred(t[1].split(" ")[0]));
			combo.select(Math.max(0, i));
			combo.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
			combos.put(t[1], combo);
		}
		Composite buttons = ReaderDialog.buttons(shell);
		Button defaults = ReaderDialog.button(buttons, "Defaults");
		Button cancel = ReaderDialog.button(buttons, "Cancel");
		Button ok = ReaderDialog.button(buttons, "OK");
		defaults.addListener(SWT.Selection, e -> combos.values().forEach(x -> x.select(0)));
		cancel.addListener(SWT.Selection, e -> shell.close());
		ok.addListener(SWT.Selection, e -> {
			for (Map.Entry<String, Combo> entry : combos.entrySet()) {
				String v = entry.getValue().getText();
				for (String type : entry.getKey().split(" ")) {
					ImageReaders.setPreferred(type, ASK.equals(v) ? "" : v);
				}
			}
			shell.close();
		});
		shell.setDefaultButton(ok);
		ReaderDialog.show(parent, shell);
	}
}
