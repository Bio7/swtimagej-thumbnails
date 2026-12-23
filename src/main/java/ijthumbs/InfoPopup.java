// SPDX-License-Identifier: EPL-2.0
package ijthumbs;

import java.util.ArrayList;
import java.util.List;

import org.eclipse.swt.SWT;
import org.eclipse.swt.graphics.Point;
import org.eclipse.swt.graphics.Rectangle;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Text;

/**
 * The information windows of the thumbnails: the information button of a
 * thumbnail (or Cmd/Ctrl+I) opens a window with the information of its image
 * which stays open until it is closed (several windows can be opened, e.g., to
 * compare images).
 */
final class InfoPopup {

	private final ThumbnailGrid grid;
	private final List<Shell> pinned = new ArrayList<Shell>();

	InfoPopup(ThumbnailGrid grid) {
		this.grid = grid;
		grid.addListener(SWT.Dispose, e -> {
			for (Shell s : new ArrayList<Shell>(pinned)) {
				if (!s.isDisposed()) {
					s.dispose();
				}
			}
		});
	}

	/** Opens the information of the image of the thumbnail at the point (display coordinates). */
	void open(ThumbnailGrid.Item item, Point at) {
		pin(item, at);
	}

	/* A window with the complete information which stays open until it is closed! */
	private void pin(ThumbnailGrid.Item item, Point at) {
		Shell shell = new Shell(grid.getShell(), SWT.DIALOG_TRIM | SWT.RESIZE | SWT.MODELESS);
		shell.setText(item.file.getName());
		shell.setLayout(new GridLayout(1, false));
		Text text = new Text(shell, SWT.MULTI | SWT.READ_ONLY | SWT.V_SCROLL | SWT.H_SCROLL);
		text.setText(ThumbnailGrid.tooltip(item));
		text.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
		Rectangle area = grid.getMonitor().getClientArea();
		Point size = shell.computeSize(SWT.DEFAULT, SWT.DEFAULT);
		size.x = Math.max(300, Math.min(size.x + 20, Math.min(700, area.width)));
		size.y = Math.max(150, Math.min(size.y + 20, Math.min(600, area.height)));
		int x = Math.max(area.x, Math.min(at.x, area.x + area.width - size.x));
		int y = Math.max(area.y, Math.min(at.y, area.y + area.height - size.y));
		shell.setBounds(x, y, size.x, size.y);
		/* Escape closes the window! */
		shell.addListener(SWT.Traverse, e -> {
			if (e.detail == SWT.TRAVERSE_ESCAPE) {
				shell.close();
			}
		});
		text.addListener(SWT.Traverse, e -> {
			if (e.detail == SWT.TRAVERSE_ESCAPE) {
				shell.close();
			}
		});
		pinned.add(shell);
		shell.addListener(SWT.Dispose, e -> pinned.remove(shell));
		shell.open();
		text.setSelection(0);
	}
}
