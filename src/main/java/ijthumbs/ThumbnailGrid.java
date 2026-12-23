// SPDX-License-Identifier: EPL-2.0
package ijthumbs;

import java.io.File;
import java.lang.ref.SoftReference;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.Function;

import org.eclipse.swt.SWT;
import org.eclipse.swt.graphics.Color;
import org.eclipse.swt.graphics.Font;
import org.eclipse.swt.graphics.FontData;
import org.eclipse.swt.graphics.GC;
import org.eclipse.swt.graphics.Image;
import org.eclipse.swt.graphics.ImageData;
import org.eclipse.swt.graphics.ImageDataProvider;
import org.eclipse.swt.graphics.Point;
import org.eclipse.swt.graphics.RGB;
import org.eclipse.swt.graphics.Rectangle;
import org.eclipse.swt.widgets.Canvas;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Event;
import org.eclipse.swt.widgets.ScrollBar;

/**
 * A canvas which displays thousands of thumbnails without operating system
 * resources per thumbnail. The thumbnails are kept as image data and only the
 * visible area is composed into one temporary image when the canvas is painted
 * (one image handle at a time). Must be used in the UI thread, except
 * {@link #setData(int, Item, ThumbData)}.
 */
class ThumbnailGrid extends Canvas {

	/**
	 * A file of the grid and its thumbnail. The pixels are softly referenced (the
	 * garbage collector can release them if the memory is low, they are reloaded
	 * from the cache when they are painted again), the information is kept.
	 */
	static final class Item {
		final File file;
		private volatile SoftReference<ThumbData> thumb;
		/* True when the thumbnail has been loaded once! */
		volatile boolean loaded;
		volatile boolean stack;
		volatile String info;
		volatile int width, height;
		boolean reloading;
		/* The thumbnail scaled to the zoom and to the overview (cached)! */
		SoftReference<ImageData> zoomed, tiny;
		volatile ImageData mini;
		int zoomedSize, tinySize;

		Item(File file) {
			this.file = file;
		}

		/** The thumbnail or null if it is not loaded (or released). */
		ThumbData thumb() {
			SoftReference<ThumbData> r = thumb;
			return r == null ? null : r.get();
		}

		void set(ThumbData d) {
			/* A small copy for the overview is kept (never released)! */
			ImageData src = d.data;
			double t = Math.min(1.0, (double) MINI / Math.max(src.width, src.height));
			mini = t < 1 ? src.scaledTo(Math.max(1, (int) Math.round(src.width * t)), Math.max(1, (int) Math.round(src.height * t))) : src;
			stack = d.stack;
			info = d.info;
			width = d.width;
			height = d.height;
			thumb = new SoftReference<ThumbData>(d);
			loaded = true;
		}
	}

	/* Loads a released thumbnail again (from the cache)! */
	private Function<File, ThumbData> reloader;
	private final ExecutorService reloadPool = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "Thumbnail reload");
		t.setDaemon(true);
		return t;
	});

	private static final int MARGIN = 10;
	/* The size of the copies for the overview in pixels! */
	private static final int MINI = 32;

	private Item[] items = new Item[0];
	private int generation;
	/*
	 * Files of several folders (a recursive listing): the common folder of all files,
	 * a header is shown above the thumbnails of each folder (null: no headers)!
	 */
	private String headerBase;
	private Lines lines;
	/* The thumbnail size in points and the size of the thumbnail pixels! */
	private int thumbSize = 50;
	private int pixelSize = 50;
	/* The number of thumbnails in a row (0 to fit the width of the canvas)! */
	private int columns = 15;
	private double zoom = 1.0;
	private int originX, originY;
	private int hover = -1;
	/* The selected item (selected with a click, null if none)! */
	private Item selected;
	private boolean redrawScheduled;
	private Consumer<Item> openListener, folderListener;
	private Runnable viewportListener;
	private Color hoverColor, frameColor, textColor;
	/* The information of the thumbnail under the mouse! */
	private final InfoPopup info;

	ThumbnailGrid(Composite parent) {
		super(parent, SWT.V_SCROLL | SWT.H_SCROLL | SWT.DOUBLE_BUFFERED | SWT.NO_BACKGROUND);
		setBackground(parent.getBackground());
		updateColors(getBackground().getRGB());
		addListener(SWT.Paint, guard("ThumbnailGrid painting", this::paint));
		addListener(SWT.Resize, e -> {
			updateScrollBars();
			if (columns == 0) {
				/* The thumbnails are arranged again! */
				redraw();
				fireViewport();
			}
		});
		getVerticalBar().addListener(SWT.Selection, e -> scrollTo(originX, getVerticalBar().getSelection()));
		getHorizontalBar().addListener(SWT.Selection, e -> scrollTo(getHorizontalBar().getSelection(), originY));
		addListener(SWT.MouseMove, e -> {
			int i = indexAt(e.x, e.y);
			setHover(i);
			/* The hand over the information button */
			boolean button = i >= 0 && infoButton(i).contains(e.x, e.y);
			setCursor(button ? getDisplay().getSystemCursor(SWT.CURSOR_HAND) : null);
		});
		addListener(SWT.MouseExit, e -> setHover(-1));
		addListener(SWT.MouseUp, this::mouseUp);
		addListener(SWT.MouseDoubleClick, this::mouseDoubleClick);
		info = new InfoPopup(this);
		addListener(SWT.MouseDown, e -> setFocus());
		addListener(SWT.KeyDown, this::keyDown);
		/* Also called if the parent is disposed (dispose() of this control is not called then)! */
		addListener(SWT.Dispose, e -> {
			items = new Item[0];
			reloadPool.shutdownNow();
		});
	}

	/* The errors reported already (once per listener and type) */
	private static final java.util.Set<String> REPORTED = java.util.concurrent.ConcurrentHashMap.newKeySet();

	/*
	 * A listener which skips disposed widgets and doesn't throw (painting runs in the drawing
	 * callback of the operating system): an error is reported once on stderr.
	 */
	static org.eclipse.swt.widgets.Listener guard(String name, org.eclipse.swt.widgets.Listener listener) {
		return event -> {
			if (event.widget != null && event.widget.isDisposed()) {
				return;
			}
			try {
				listener.handleEvent(event);
			} catch (RuntimeException | LinkageError e) {
				if (REPORTED.add(name + "|" + e.getClass().getName())) {
					System.err.println(name + ": " + e);
					e.printStackTrace();
				}
			}
		};
	}

	/* The background of the colours (the theme can change it after the creation, e.g., dark) */
	private RGB colorsFor;

	/* The colours of the frames and the text for the background */
	private void updateColors(RGB b) {
		colorsFor = b;
		boolean dark = (b.red + b.green + b.blue) / 3 < 128;
		hoverColor = new Color(dark ? new RGB(90, 140, 210) : new RGB(60, 120, 215));
		frameColor = new Color(dark ? new RGB(85, 85, 85) : new RGB(200, 200, 200));
		textColor = new Color(dark ? new RGB(220, 220, 220) : new RGB(40, 40, 40));
	}

	/** Sets the function which loads a thumbnail again if it was released (in a background thread). */
	void setReloader(Function<File, ThumbData> reloader) {
		this.reloader = reloader;
	}

	/* Reloads a released thumbnail in the background (a deleted file is removed)! */
	private void reload(Item item) {
		Function<File, ThumbData> r = reloader;
		if (r == null || item.reloading) {
			return;
		}
		item.reloading = true;
		final int gen = generation;
		reloadPool.execute(() -> {
			if (!item.file.exists()) {
				getDisplay().asyncExec(() -> {
					if (!isDisposed()) {
						removeDeleted(item);
					}
				});
				return;
			}
			ThumbData d = r.apply(item.file);
			getDisplay().asyncExec(() -> item.reloading = false);
			setData(gen, item, d);
		});
	}

	/** Removes the item of a deleted file and reports it (System.out). */
	void removeDeleted(Item item) {
		int index = java.util.Arrays.asList(items).indexOf(item);
		if (index < 0) {
			return;
		}
		Item[] newItems = new Item[items.length - 1];
		System.arraycopy(items, 0, newItems, 0, index);
		System.arraycopy(items, index + 1, newItems, index, items.length - index - 1);
		items = newItems;
		hover = -1;
		if (selected == item) {
			selected = null;
		}
		System.out.println("Thumbnails: " + item.file.getAbsolutePath() + ": the file has been deleted, the thumbnail is removed");
		updateScrollBars();
		redraw();
		fireViewport();
	}

	/** Called with an item when it is double clicked (left button). */
	void setOpenListener(Consumer<Item> listener) {
		this.openListener = listener;
	}

	/** Called with an item when it is double clicked with the right button. */
	void setFolderListener(Consumer<Item> listener) {
		this.folderListener = listener;
	}

	/** Called when the visible area or the content changes (for the overview). */
	void setViewportListener(Runnable listener) {
		this.viewportListener = listener;
	}

	/**
	 * Displays the files (thumbnails are added with setData). Returns the
	 * generation of this content, which setData needs. The scroll position is kept
	 * if keepPosition is true (e.g., for a refresh).
	 */
	int setFiles(File[] files, int thumbSize, int pixelSize, boolean keepPosition) {
		/* The files of a folder together (in the order of the first file of each folder)! */
		java.util.LinkedHashMap<String, java.util.List<File>> folders = new java.util.LinkedHashMap<String, java.util.List<File>>();
		for (File f : files) {
			folders.computeIfAbsent(String.valueOf(f.getParent()), k -> new java.util.ArrayList<File>()).add(f);
		}
		Item[] newItems = new Item[files.length];
		int n = 0;
		for (java.util.List<File> list : folders.values()) {
			for (File f : list) {
				newItems[n++] = new Item(f);
			}
		}
		headerBase = folders.size() > 1 ? commonFolder(folders.keySet()) : null;
		lines = null;
		this.items = newItems;
		this.thumbSize = thumbSize;
		this.pixelSize = pixelSize;
		this.hover = -1;
		/* A refresh keeps the selected file! */
		Item old = selected;
		this.selected = null;
		if (keepPosition && old != null) {
			for (Item it : newItems) {
				if (it.file.equals(old.file)) {
					selected = it;
					break;
				}
			}
		}
		if (!keepPosition) {
			originX = originY = 0;
		}
		generation++;
		updateScrollBars();
		redraw();
		return generation;
	}

	Item[] getItems() {
		return items;
	}

	/**
	 * Sets the thumbnail of an item (of the array returned by getItems after
	 * setFiles). Can be called in any thread.
	 */
	void setData(int gen, Item item, ThumbData data) {
		if (gen != generation) {
			return;
		}
		item.set(data);
		scheduleRedraw();
	}

	/* Coalesces the redraws of many thumbnails which are loaded in parallel! */
	private void scheduleRedraw() {
		synchronized (this) {
			if (redrawScheduled) {
				return;
			}
			redrawScheduled = true;
		}
		getDisplay().asyncExec(() -> {
			synchronized (ThumbnailGrid.this) {
				redrawScheduled = false;
			}
			if (!isDisposed()) {
				redraw();
				fireViewport();
			}
		});
	}

	/** Sets the number of thumbnails in a row (0 to fit the width of the canvas). */
	void setColumns(int columns) {
		this.columns = Math.max(0, columns);
		updateScrollBars();
		redraw();
		fireViewport();
	}

	void setZoom(double zoom) {
		this.zoom = zoom;
		for (Item it : items) {
			it.zoomed = null;
		}
		updateScrollBars();
		redraw();
		fireViewport();
	}

	/* --- Geometry (in points) --- */

	private int box() {
		return Math.max(8, (int) Math.round(thumbSize * zoom));
	}

	private int labelHeight() {
		return box() >= 80 ? 18 : 0;
	}

	int cellWidth() {
		return box() + Math.max(10, box() / 5);
	}

	int cellHeight() {
		return box() + labelHeight() + Math.max(10, box() / 5);
	}

	/* The number of thumbnails in a row (computed from the width if they fit)! */
	private int cols() {
		if (columns > 0) {
			return columns;
		}
		return Math.max(1, (getClientArea().width - 2 * MARGIN) / cellWidth());
	}

	/*
	 * The lines of the content: a header of a folder or a row of thumbnails (the
	 * items from first to end). Computed again if the columns or the size change.
	 */
	private static final class Lines {
		int columns, cw, ch, count;
		int[] lineY, lineFirst, lineEnd;
		boolean[] header;
		int[] itemY;
		int height;
	}

	private int headerHeight() {
		return 28;
	}

	private Lines lines() {
		int columns = cols(), cw = cellWidth(), ch = cellHeight();
		Lines l = lines;
		if (l != null && l.columns == columns && l.cw == cw && l.ch == ch && l.count == items.length) {
			return l;
		}
		l = new Lines();
		l.columns = columns;
		l.cw = cw;
		l.ch = ch;
		l.count = items.length;
		java.util.List<int[]> lines = new java.util.ArrayList<int[]>(); // y, first, end, header
		l.itemY = new int[items.length];
		int y = MARGIN, i = 0;
		while (i < items.length) {
			String folder = String.valueOf(items[i].file.getParent());
			int end = i;
			while (end < items.length && (headerBase == null || folder.equals(String.valueOf(items[end].file.getParent())))) {
				end++;
			}
			if (headerBase != null) {
				lines.add(new int[] { y, i, end, 1 });
				y += headerHeight();
			}
			for (int r = i; r < end; r += columns) {
				int re = Math.min(end, r + columns);
				lines.add(new int[] { y, r, re, 0 });
				for (int k = r; k < re; k++) {
					l.itemY[k] = y;
				}
				y += ch;
			}
			i = end;
		}
		int n = lines.size();
		l.lineY = new int[n];
		l.lineFirst = new int[n];
		l.lineEnd = new int[n];
		l.header = new boolean[n];
		for (int k = 0; k < n; k++) {
			int[] a = lines.get(k);
			l.lineY[k] = a[0];
			l.lineFirst[k] = a[1];
			l.lineEnd[k] = a[2];
			l.header[k] = a[3] == 1;
		}
		l.height = y + MARGIN;
		this.lines = l;
		return l;
	}

	/* The line at the content y (the last line which starts above), -1 above the first line */
	private static int lineAt(Lines l, int y) {
		int lo = 0, hi = l.lineY.length - 1, found = -1;
		while (lo <= hi) {
			int mid = (lo + hi) >>> 1;
			if (l.lineY[mid] <= y) {
				found = mid;
				lo = mid + 1;
			} else {
				hi = mid - 1;
			}
		}
		return found;
	}

	/* The line of an item */
	private static int lineOf(Lines l, int index) {
		int k = lineAt(l, l.itemY[index]);
		while (k >= 0 && l.header[k]) {
			k++;
		}
		return k;
	}

	/* The common folder of the folders (the header shows the path relative to it) */
	private static String commonFolder(java.util.Collection<String> folders) {
		String common = null;
		for (String f : folders) {
			if (common == null) {
				common = f;
				continue;
			}
			while (!(f.equals(common) || f.startsWith(common + File.separator))) {
				int s = common.lastIndexOf(File.separatorChar);
				if (s <= 0) {
					return "";
				}
				common = common.substring(0, s);
			}
		}
		return common == null ? "" : common;
	}

	/* The text of the header of a folder: the path relative to the common folder (and the number of images) */
	private String headerText(int first, int end) {
		String folder = String.valueOf(items[first].file.getParent());
		String rel = folder.length() > headerBase.length() && folder.startsWith(headerBase) ? folder.substring(headerBase.length() + 1) : new File(folder).getName();
		if (folder.equals(headerBase)) {
			rel = new File(folder).getName();
		}
		int n = end - first;
		return rel + "   (" + n + (n == 1 ? " file)" : " files)");
	}

	/** The size of the whole content in points. */
	Point getContentSize() {
		Lines l = lines();
		return new Point(2 * MARGIN + Math.min(l.columns, Math.max(1, items.length)) * l.cw, Math.max(2 * MARGIN, l.height));
	}

	/** The visible part of the content in content coordinates. */
	Rectangle getViewport() {
		Rectangle ca = getClientArea();
		return new Rectangle(originX, originY, ca.width, ca.height);
	}

	/** The bounds of the cell of an item in content coordinates. */
	Rectangle cellBounds(int index) {
		Lines l = lines();
		int k = lineOf(l, index);
		int col = index - l.lineFirst[k];
		return new Rectangle(MARGIN + col * l.cw, l.itemY[index], l.cw, l.ch);
	}

	private int indexAt(int x, int y) {
		Lines l = lines();
		int cx = x + originX - MARGIN, cy = y + originY;
		int k = lineAt(l, cy);
		if (cx < 0 || k < 0 || l.header[k] || cy >= l.lineY[k] + l.ch) {
			return -1;
		}
		int col = cx / l.cw, i = l.lineFirst[k] + col;
		return col < l.columns && i < l.lineEnd[k] ? i : -1;
	}

	/* The header line at the point (window coordinates), or -1 */
	private int headerAt(int x, int y) {
		if (headerBase == null) {
			return -1;
		}
		Lines l = lines();
		int k = lineAt(l, y + originY);
		return k >= 0 && l.header[k] && y + originY < l.lineY[k] + headerHeight() ? k : -1;
	}

	/** Scrolls to the given origin (content coordinates). */
	void scrollTo(int x, int y) {
		Point content = getContentSize();
		Rectangle ca = getClientArea();
		int nx = Math.max(0, Math.min(x, content.x - ca.width));
		int ny = Math.max(0, Math.min(y, content.y - ca.height));
		if (nx != originX || ny != originY) {
			originX = nx;
			originY = ny;
			overviewFrozen = false;
			getHorizontalBar().setSelection(nx);
			getVerticalBar().setSelection(ny);
			redraw();
			fireViewport();
		}
	}

	private void updateScrollBars() {
		Point content = getContentSize();
		Rectangle ca = getClientArea();
		ScrollBar v = getVerticalBar(), h = getHorizontalBar();
		v.setValues(Math.min(originY, Math.max(0, content.y - ca.height)), 0, content.y, Math.max(1, ca.height), cellHeight() / 2, Math.max(1, ca.height - 20));
		h.setValues(Math.min(originX, Math.max(0, content.x - ca.width)), 0, content.x, Math.max(1, ca.width), cellWidth() / 2, Math.max(1, ca.width - 20));
		v.setVisible(content.y > ca.height);
		h.setVisible(content.x > ca.width);
		originX = h.getSelection();
		originY = v.getSelection();
		if (content.y <= ca.height) {
			originY = 0;
		}
		if (content.x <= ca.width) {
			originX = 0;
		}
	}

	private void fireViewport() {
		if (viewportListener != null) {
			viewportListener.run();
		}
	}

	private void setHover(int index) {
		if (index == hover) {
			return;
		}
		hover = index;
		redraw();
	}

	/* A click selects a thumbnail (a click on the background removes the selection)! */
	private void mouseUp(Event e) {
		if (e.button != 1 && e.button != 3) {
			return;
		}
		int i = indexAt(e.x, e.y);
		Item item = i < 0 ? null : items[i];
		if (e.button == 1 && item != null && infoButton(i).contains(e.x, e.y)) {
			info.open(item, toDisplay(e.x + 8, e.y + 8));
		}
		if (item != selected) {
			selected = item;
			redraw();
		}
	}

	/* A double click opens the image, a double click with the right button the folder! */
	private void mouseDoubleClick(Event e) {
		int i = indexAt(e.x, e.y);
		if (i >= 0 && infoButton(i).contains(e.x, e.y)) {
			/* The information button opens no image */
			return;
		}
		if (i < 0) {
			/* A double click on the header of a folder opens the folder! */
			int h = headerAt(e.x, e.y);
			if (h >= 0 && folderListener != null) {
				folderListener.accept(items[lines().lineFirst[h]]);
			}
			return;
		}
		if (e.button == 1 && openListener != null) {
			openListener.accept(items[i]);
		} else if (e.button == 3 && folderListener != null) {
			folderListener.accept(items[i]);
		}
	}

	/*
	 * The arrow keys, Home, End, Page Up and Page Down move the selection, Enter
	 * opens the selected image!
	 */
	private void keyDown(Event e) {
		if (items.length == 0) {
			return;
		}
		int current = selected == null ? -1 : java.util.Arrays.asList(items).indexOf(selected);
		/* Cmd/Ctrl+I: the information of the selected image */
		if ((e.stateMask & SWT.MOD1) != 0 && (e.keyCode == 'i' || e.keyCode == 'I')) {
			if (current >= 0) {
				Rectangle b = infoButton(current);
				info.open(items[current], toDisplay(b.x + b.width, b.y + b.height));
			}
			e.doit = false;
			return;
		}
		int page = Math.max(1, getClientArea().height / cellHeight());
		int next;
		switch (e.keyCode) {
		case SWT.CR:
		case SWT.KEYPAD_CR:
			if (current >= 0 && openListener != null) {
				openListener.accept(items[current]);
			}
			return;
		case SWT.ARROW_RIGHT:
			next = current + 1;
			break;
		case SWT.ARROW_LEFT:
			next = current - 1;
			break;
		case SWT.ARROW_DOWN:
			next = current < 0 ? 0 : vertical(current, 1);
			break;
		case SWT.ARROW_UP:
			next = vertical(current, -1);
			break;
		case SWT.PAGE_DOWN:
			next = current < 0 ? 0 : vertical(current, page);
			break;
		case SWT.PAGE_UP:
			next = vertical(current, -page);
			break;
		case SWT.HOME:
			next = 0;
			break;
		case SWT.END:
			next = items.length - 1;
			break;
		default:
			return;
		}
		e.doit = false;
		/* Without a selection the first thumbnail is selected! */
		if (current < 0) {
			next = 0;
		}
		if (next < 0 || next >= items.length) {
			/* Page keys and the last row move to the first or last thumbnail! */
			if (e.keyCode == SWT.PAGE_DOWN || e.keyCode == SWT.ARROW_DOWN) {
				next = items.length - 1;
			} else if (e.keyCode == SWT.PAGE_UP || e.keyCode == SWT.ARROW_UP) {
				next = 0;
			} else {
				return;
			}
		}
		select(next);
	}

	/*
	 * The item rows lines below (rows > 0) or above in the same column (the last of a
	 * shorter row), -1 or items.length beyond the first or last row. Header lines are
	 * skipped!
	 */
	private int vertical(int index, int rows) {
		if (index < 0) {
			return -1;
		}
		Lines l = lines();
		int k = lineOf(l, index);
		int col = index - l.lineFirst[k];
		int step = rows > 0 ? 1 : -1;
		for (int n = Math.abs(rows); n > 0;) {
			k += step;
			if (k < 0) {
				return -1;
			}
			if (k >= l.lineY.length) {
				return items.length;
			}
			if (!l.header[k]) {
				n--;
			}
		}
		return Math.min(l.lineEnd[k] - 1, l.lineFirst[k] + col);
	}

	/* Selects the thumbnail and scrolls it into the visible area! */
	private void select(int index) {
		selected = items[index];
		Rectangle cell = cellBounds(index);
		Rectangle v = getViewport();
		int x = originX, y = originY;
		if (cell.y < v.y) {
			y = cell.y - MARGIN;
		} else if (cell.y + cell.height > v.y + v.height) {
			y = cell.y + cell.height + MARGIN - v.height;
		}
		if (cell.x < v.x) {
			x = cell.x - MARGIN;
		} else if (cell.x + cell.width > v.x + v.width) {
			x = cell.x + cell.width + MARGIN - v.width;
		}
		scrollTo(x, y);
		redraw();
	}

	/** The selected item (null if none). */
	Item getSelection() {
		return selected;
	}

	/** The tooltip of an item: the image information or the file information. */
	static String tooltip(Item item) {
		if (item.info != null) {
			return item.info;
		}
		File f = item.file;
		double kb = f.length() / 1024.0;
		String s = " Directory:  " + f.getParent() + "\n File name: " + f.getName() + "\n File size:    " + String.format("%.2f kb | %.2f mb", kb, kb / 1024);
		if (item.width > 0) {
			s += "\n Width:       " + item.width + "\n Height:      " + item.height;
		}
		return s;
	}

	/* --- Painting --- */

	/* The device pixels per point (2 on a Retina display)! */
	private double deviceScale() {
		return Math.max(1, getMonitor().getZoom() / 100.0);
	}

	/* The thumbnail in the size of the zoomed box in device pixels! */
	private ImageData pixels(int index, int boxPx) {
		Item item = items[index];
		ThumbData d = item.thumb();
		if (d == null) {
			if (item.loaded) {
				reload(item);
			}
			return null;
		}
		ImageData src = d.data;
		if (boxPx == pixelSize) {
			return src;
		}
		ImageData z = item.zoomed == null ? null : item.zoomed.get();
		if (z == null || item.zoomedSize != boxPx) {
			double f = (double) boxPx / pixelSize;
			z = src.scaledTo(Math.max(1, (int) Math.round(src.width * f)), Math.max(1, (int) Math.round(src.height * f)));
			item.zoomed = new SoftReference<ImageData>(z);
			item.zoomedSize = boxPx;
		}
		return z;
	}

	private void paint(Event e) {
		GC gc = e.gc;
		RGB background = getBackground().getRGB();
		if (!background.equals(colorsFor)) {
			updateColors(background);
		}
		Rectangle clip = new Rectangle(e.x, e.y, e.width, e.height);
		gc.setBackground(getBackground());
		gc.fillRectangle(clip);
		if (items.length == 0 || clip.width <= 0 || clip.height <= 0) {
			return;
		}
		double scale = deviceScale();
		int box = box();
		/* The box in device pixels (the thumbnails have pixelSize pixels at zoom 1)! */
		int boxPx = (int) Math.round(box * pixelSize / (double) thumbSize);
		/* The lines and cells which intersect the clip area! */
		Lines lay = lines();
		int cw = lay.cw, ch = lay.ch;
		int firstLine = Math.max(0, lineAt(lay, clip.y + originY));
		int lastLine = Math.max(firstLine, lineAt(lay, clip.y + clip.height + originY));
		int firstCol = Math.max(0, (clip.x + originX - MARGIN) / cw);
		int lastCol = Math.min(lay.columns - 1, (clip.x + clip.width + originX - MARGIN) / cw);

		/* All visible thumbnails are composed into one image (one handle)! */
		int vw = (int) Math.ceil(clip.width * scale), vh = (int) Math.ceil(clip.height * scale);
		ImageData vp = new ImageData(vw, vh, 24, ThumbData.PALETTE);
		RGB bg = getBackground().getRGB();
		int[] bgRow = new int[vw];
		java.util.Arrays.fill(bgRow, (bg.red << 16) | (bg.green << 8) | bg.blue);
		for (int y = 0; y < vh; y++) {
			vp.setPixels(0, y, vw, bgRow, 0);
		}
		boolean any = false;
		for (int line = firstLine; line <= lastLine && line < lay.lineY.length; line++) {
			if (lay.header[line]) {
				continue;
			}
			for (int col = firstCol; col <= lastCol; col++) {
				int i = lay.lineFirst[line] + col;
				if (i >= lay.lineEnd[line]) {
					break;
				}
				ImageData px = pixels(i, boxPx);
				if (px == null) {
					continue;
				}
				Rectangle cell = cellBounds(i);
				/* The thumbnail is centered in its box (device pixels relative to the clip)! */
				double bx = (cell.x - originX - clip.x + (cw - box) / 2.0) * scale;
				double by = (cell.y - originY - clip.y + (ch - labelHeight() - box) / 2.0) * scale;
				int dx = (int) Math.round(bx + (box * scale - px.width) / 2);
				int dy = (int) Math.round(by + (box * scale - px.height) / 2);
				blit(px, vp, dx, dy);
				any = true;
			}
		}
		if (any) {
			final ImageData data = vp;
			final double s = scale;
			ImageDataProvider provider = zoomLevel -> {
				if (Math.abs(zoomLevel / 100.0 - s) < 0.01) {
					return data;
				}
				double f = zoomLevel / 100.0 / s;
				return data.scaledTo(Math.max(1, (int) Math.round(data.width * f)), Math.max(1, (int) Math.round(data.height * f)));
			};
			Image image = new Image(getDisplay(), provider);
			try {
				gc.drawImage(image, clip.x, clip.y);
			} finally {
				image.dispose();
			}
		}
		/* Frames, labels and stack marks are drawn with the GC! */
		gc.setAntialias(SWT.ON);
		gc.setTextAntialias(SWT.ON);
		int lh = labelHeight();
		for (int line = firstLine; line <= lastLine && line < lay.lineY.length; line++) {
			if (lay.header[line]) {
				paintHeader(gc, lay, line);
				continue;
			}
			for (int col = firstCol; col <= lastCol; col++) {
				int i = lay.lineFirst[line] + col;
				if (i >= lay.lineEnd[line]) {
					break;
				}
				Item item = items[i];
				Rectangle cell = cellBounds(i);
				int bx = cell.x - originX + (cw - box) / 2;
				int by = cell.y - originY + (ch - lh - box) / 2;
				ThumbData d = item.thumb();
				if (!item.loaded) {
					/* Still loading! */
					gc.setForeground(frameColor);
					gc.setLineDash(new int[] { 3, 3 });
					gc.drawRoundRectangle(bx, by, box, box, 6, 6);
					gc.setLineDash(null);
				} else if (d != null && d.stack) {
					/* A stack: two frames behind the thumbnail (in the size of the image)! */
					int iw = (int) Math.round(d.data.width * box / (double) pixelSize);
					int ih = (int) Math.round(d.data.height * box / (double) pixelSize);
					int ix = bx + (box - iw) / 2, iy = by + (box - ih) / 2;
					gc.setForeground(frameColor);
					gc.drawRectangle(ix + 3, iy - 3, iw - 1, ih - 1);
					gc.drawRectangle(ix + 6, iy - 6, iw - 1, ih - 1);
				}
				boolean isSelected = item == selected;
				if (isSelected || i == hover) {
					/* The selection has a thick frame, the hover a thin one! */
					gc.setForeground(hoverColor);
					gc.setLineWidth(isSelected ? 3 : 1);
					gc.drawRoundRectangle(bx - 4, by - 4, box + 8, box + 8 + lh, 8, 8);
					gc.setLineWidth(1);
					if (item.loaded) {
						paintInfoButton(gc, infoButton(i));
					}
				}
				if (lh > 0) {
					String name = shorten(gc, item.file.getName(), cw - 6);
					int tw = gc.textExtent(name).x;
					int tx = cell.x - originX + (cw - tw) / 2;
					if (isSelected) {
						/* The name of the selected thumbnail is highlighted! */
						gc.setBackground(hoverColor);
						gc.fillRoundRectangle(tx - 3, by + box + 2, tw + 6, lh - 2, 6, 6);
						gc.setForeground(getDisplay().getSystemColor(SWT.COLOR_WHITE));
					} else {
						gc.setForeground(textColor);
					}
					gc.drawText(name, tx, by + box + 3, true);
				}
			}
		}
	}

	/* The size of the information button (the button is in the upper right corner of a thumbnail) */
	private static final int INFO_SIZE = 18;

	/* The information button of a thumbnail in window coordinates (as the thumbnail in paint()) */
	private Rectangle infoButton(int index) {
		Lines lay = lines();
		int box = box();
		Rectangle cell = cellBounds(index);
		int bx = cell.x - originX + (lay.cw - box) / 2;
		int by = cell.y - originY + (lay.ch - labelHeight() - box) / 2;
		return new Rectangle(bx + box - INFO_SIZE + 2, by - 2, INFO_SIZE, INFO_SIZE);
	}

	/* A round button with an "i" (drawn, no image) */
	private void paintInfoButton(GC gc, Rectangle b) {
		gc.setBackground(hoverColor);
		gc.fillOval(b.x, b.y, b.width, b.height);
		gc.setForeground(getDisplay().getSystemColor(SWT.COLOR_WHITE));
		gc.setLineWidth(1);
		gc.drawOval(b.x, b.y, b.width - 1, b.height - 1);
		Font old = gc.getFont();
		gc.setFont(boldFont());
		Point t = gc.textExtent("i");
		gc.drawText("i", b.x + (b.width - t.x) / 2, b.y + (b.height - t.y) / 2, true);
		gc.setFont(old);
	}

	/* The header of a folder: its path (relative to the common folder) and a line below! */
	private void paintHeader(GC gc, Lines lay, int line) {
		int y = lay.lineY[line] - originY;
		int x = MARGIN - originX;
		int width = Math.max(getClientArea().width, getContentSize().x) - 2 * MARGIN;
		String text = headerText(lay.lineFirst[line], lay.lineEnd[line]);
		Font old = gc.getFont();
		Font bold = boldFont();
		gc.setFont(bold);
		gc.setForeground(textColor);
		int th = gc.textExtent(text).y;
		gc.drawText(shorten(gc, text, Math.max(20, width)), x + 2, y + (headerHeight() - th) / 2 - 1, true);
		gc.setFont(old);
		gc.setForeground(frameColor);
		gc.drawLine(x, y + headerHeight() - 4, x + width, y + headerHeight() - 4);
	}

	private Font bold;

	private Font boldFont() {
		if (bold == null || bold.isDisposed()) {
			FontData[] fd = getFont().getFontData();
			for (FontData d : fd) {
				d.setStyle(SWT.BOLD);
			}
			bold = new Font(getDisplay(), fd);
			addListener(SWT.Dispose, e -> bold.dispose());
		}
		return bold;
	}

	/* Copies the source rows into the destination (same pixel format), clipped! */
	private static void blit(ImageData src, ImageData dst, int dx, int dy) {
		int sx0 = Math.max(0, -dx), sy0 = Math.max(0, -dy);
		int w = Math.min(src.width - sx0, dst.width - Math.max(0, dx));
		int h = Math.min(src.height - sy0, dst.height - Math.max(0, dy));
		if (w <= 0 || h <= 0) {
			return;
		}
		int bpp = 3;
		for (int y = 0; y < h; y++) {
			System.arraycopy(src.data, (sy0 + y) * src.bytesPerLine + sx0 * bpp, dst.data, (Math.max(0, dy) + y) * dst.bytesPerLine + Math.max(0, dx) * bpp, w * bpp);
		}
	}

	private static String shorten(GC gc, String text, int width) {
		if (gc.textExtent(text).x <= width) {
			return text;
		}
		String ell = "…";
		int lo = 0, hi = text.length();
		while (lo < hi) {
			int mid = (lo + hi + 1) / 2;
			if (gc.textExtent(text.substring(0, mid) + ell).x <= width) {
				lo = mid;
			} else {
				hi = mid - 1;
			}
		}
		return text.substring(0, lo) + ell;
	}

	/** Paints the whole content scaled into the given area (for the overview, one image handle). */
	void paintOverview(GC gc, Rectangle area) {
		Point content = getContentSize();
		if (items.length == 0 || area.width <= 0 || area.height <= 0) {
			return;
		}
		double scale = deviceScale();
		/* The overview fits the width (a tall content is shown in the part around the visible area)! */
		double f = overviewScale(area, content);
		double off = overviewOffset(area, content, f);
		int box = box();
		int cw = cellWidth(), ch = cellHeight();
		int vw = (int) Math.ceil(area.width * scale), vh = (int) Math.ceil(area.height * scale);
		ImageData vp = new ImageData(vw, vh, 24, ThumbData.PALETTE);
		RGB bg = getBackground().getRGB();
		int[] bgRow = new int[vw];
		java.util.Arrays.fill(bgRow, (bg.red << 16) | (bg.green << 8) | bg.blue);
		for (int y = 0; y < vh; y++) {
			vp.setPixels(0, y, vw, bgRow, 0);
		}
		int sizePx = Math.max(1, (int) Math.round(box * f * scale));
		Lines lay = lines();
		int firstLine = Math.max(0, lineAt(lay, (int) (off / f)));
		int lastLine = lineAt(lay, (int) ((off + area.height) / f) + 1);
		for (int line = firstLine; line <= lastLine && line < lay.lineY.length; line++) {
			if (lay.header[line]) {
				/* A folder: a line in the overview */
				int y = (int) Math.round(((lay.lineY[line] + headerHeight() - 4) * f - off) * scale);
				if (y >= 0 && y < vh) {
					int c = (frameColor.getRed() << 16) | (frameColor.getGreen() << 8) | frameColor.getBlue();
					int[] row = new int[vw];
					java.util.Arrays.fill(row, c);
					vp.setPixels(0, y, vw, row, 0);
				}
				continue;
			}
			for (int i = lay.lineFirst[line]; i < lay.lineEnd[line]; i++) {
			Item item = items[i];
			ImageData tiny = item.tiny == null ? null : item.tiny.get();
			if (tiny == null || item.tinySize != sizePx) {
				/* The kept small copy is used if it is big enough, else the thumbnail! */
				ImageData m = item.mini;
				ThumbData d = sizePx > MINI ? item.thumb() : null;
				ImageData src = d != null ? d.data : m;
				if (src == null) {
					continue;
				}
				double t = (double) sizePx / Math.max(src.width, src.height);
				tiny = src.scaledTo(Math.max(1, (int) Math.round(src.width * t)), Math.max(1, (int) Math.round(src.height * t)));
				item.tiny = new SoftReference<ImageData>(tiny);
				item.tinySize = sizePx;
			}
			Rectangle cell = cellBounds(i);
			int x = (int) Math.round(((cell.x + (cw - box) / 2.0) * f) * scale + (sizePx - tiny.width) / 2.0);
			int y = (int) Math.round(((cell.y + (ch - labelHeight() - box) / 2.0) * f - off) * scale + (sizePx - tiny.height) / 2.0);
			blit(tiny, vp, x, y);
			}
		}
		final double s = scale;
		Image image = new Image(getDisplay(), (ImageDataProvider) zoomLevel -> Math.abs(zoomLevel / 100.0 - s) < 0.01 ? vp
				: vp.scaledTo(Math.max(1, (int) Math.round(vp.width * zoomLevel / 100.0 / s)), Math.max(1, (int) Math.round(vp.height * zoomLevel / 100.0 / s))));
		try {
			gc.drawImage(image, area.x, area.y);
		} finally {
			image.dispose();
		}
		Rectangle v = getViewport();
		gc.setForeground(hoverColor);
		gc.setLineWidth(2);
		gc.drawRectangle(area.x + (int) (v.x * f), area.y + (int) (v.y * f - off), Math.max(2, (int) (v.width * f)), Math.max(2, (int) (v.height * f)));
		gc.setLineWidth(1);
	}

	/** Scrolls so that the content point which corresponds to the overview point is centered. */
	void scrollFromOverview(Rectangle area, int x, int y) {
		Point content = getContentSize();
		double f = overviewScale(area, content);
		double off = overviewOffset(area, content, f);
		Rectangle v = getViewport();
		scrollTo((int) ((x - area.x) / f) - v.width / 2, (int) ((y - area.y + off) / f) - v.height / 2);
	}

	/* The scale of the overview: it fits the width (and the height if the content is wide)! */
	private static double overviewScale(Rectangle area, Point content) {
		double fw = (double) area.width / Math.max(1, content.x);
		/* A wide and low content: the whole content in the area */
		return content.y * fw <= area.height ? Math.min(fw, (double) area.height / Math.max(1, content.y)) : fw;
	}

	/* The first shown pixel of a tall overview (scaled) and true while the mouse drags in the overview */
	private double overviewOffset;
	private boolean overviewDragging, overviewFrozen;

	/*
	 * The first shown content pixel of a tall overview (scaled): the overview is scrolled
	 * with the mouse wheel and keys (scrollOverview); if the grid is scrolled, it follows
	 * only to keep the visible area in view (not while the mouse drags in the overview)!
	 */
	private double overviewOffset(Rectangle area, Point content, double f) {
		double total = content.y * f;
		if (total <= area.height) {
			overviewOffset = 0;
			return 0;
		}
		double max = total - area.height;
		if (!overviewDragging && !overviewFrozen) {
			Rectangle v = getViewport();
			double y0 = v.y * f, y1 = (v.y + v.height) * f;
			if (y0 < overviewOffset || y1 - y0 > area.height) {
				overviewOffset = y0;
			} else if (y1 > overviewOffset + area.height) {
				overviewOffset = y1 - area.height;
			}
		}
		overviewOffset = Math.max(0, Math.min(max, overviewOffset));
		return overviewOffset;
	}

	/** After a click or drag in the overview: it stays until the grid is scrolled otherwise. */
	void setOverviewFrozen() {
		overviewFrozen = true;
	}

	/** True while the mouse drags in the overview: the overview does not follow the grid. */
	void setOverviewDragging(boolean dragging) {
		this.overviewDragging = dragging;
	}

	/**
	 * Scrolls the overview (mouse wheel, keys) by the given pixels of the overview
	 * (the grid is not scrolled). Returns true if it moved.
	 */
	boolean scrollOverview(Rectangle area, double pixels) {
		Point content = getContentSize();
		double f = overviewScale(area, content);
		double max = Math.max(0, content.y * f - area.height);
		double old = overviewOffset;
		overviewOffset = Math.max(0, Math.min(max, overviewOffset + pixels));
		/* The overview does not follow the grid until the grid is scrolled again */
		overviewFrozen = true;
		return overviewOffset != old;
	}


}
