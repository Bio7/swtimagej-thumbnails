// SPDX-License-Identifier: EPL-2.0
package ijthumbs;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.prefs.Preferences;

import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.SashForm;
import org.eclipse.swt.graphics.Image;
import org.eclipse.swt.graphics.Rectangle;
import org.eclipse.swt.layout.FillLayout;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.program.Program;
import org.eclipse.swt.widgets.Canvas;
import org.eclipse.swt.widgets.Combo;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.DirectoryDialog;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.MessageBox;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.ToolBar;
import org.eclipse.swt.widgets.ToolItem;

import ij.IJ;
import ij.ImagePlus;
import ij.WindowManager;
import ij.io.Opener;
import ij.process.LUT;

/**
 * The window of the thumbnails of a folder (optionally with its sub-folders). The thumbnails are
 * painted by a {@link ThumbnailGrid}, which needs no operating system resources per thumbnail, so
 * that thousands of images can be shown. They are created in parallel and cached in memory and on
 * disk ({@link ThumbnailCache}). A double click opens an image with ImageJ or the reader of an
 * installed plugin ({@link ImageReaders}), a double click with the right button opens the folder.
 */
public final class ThumbnailViewer {

	/* Display data is shared by all class loaders: after "Refresh Menus" this class is loaded again */
	private static final String SHELL_KEY = "ijthumbs.viewer.shell";
	/* The data key of a plugin window which an application may show in a view */
	private static final String DOCKABLE = "swtimagej.dockable";
	private static final String PREF_FOLDER = "FOLDER", PREF_SIZE = "SIZE", PREF_ROW = "INROW", PREF_RECURSIVE = "RECURSIVE";

	/* The number of files from which a recursive listing asks whether only the first ones are shown */
	private static final int MANY = 5000;

	private static final double[] ZOOM = { 0.25, 0.5, 1.0, 1.5, 2.0, 3.0, 4.0 };
	/* The selectable numbers of thumbnails in a row (0 fits the width) */
	private static final int[] IN_A_ROW = { 0, 1, 2, 3, 4, 5, 6, 8, 10, 12, 15, 20, 25, 30, 40, 50 };
	private static final String[] SIZES = { "Small", "Medium", "Large" };
	private static final int[] SIZE_POINTS = { 50, 100, 200 };

	private final Preferences prefs = Preferences.userNodeForPackage(ThumbnailViewer.class);
	private final Display display;
	private Shell shell;
	private ThumbnailGrid grid;
	private Canvas overview;
	private SashForm sash;
	private Label status;
	private ToolItem refreshItem, recursiveItem;
	private final ToolItem[] sizeItems = new ToolItem[SIZES.length];

	private File folder;
	private File[] files;
	private int sizeIndex;
	private boolean recursive;
	/* True if the next load keeps the scroll position (a refresh) */
	private volatile boolean keepPosition;
	/* Incremented for each load: a new load (or closing the window) cancels the running one */
	private final AtomicInteger loadId = new AtomicInteger();

	private ThumbnailViewer(Display display) {
		this.display = display;
	}

	/**
	 * Opens the window, or shows the open one, and loads the folder (null: the last folder of the
	 * window is not loaded again).
	 */
	public static void open(String folder) {
		Display display = Display.getDefault();
		display.syncExec(() -> {
			ThumbnailViewer viewer;
			if (display.getData(SHELL_KEY) instanceof Shell other && !other.isDisposed() && other.getData() instanceof ThumbnailViewer v) {
				viewer = v;
				/* A window which an application shows in a view (hidden shell): the application shows the view */
				if (other.isVisible()) {
					other.setMinimized(false);
					other.forceActive();
				}
			} else {
				viewer = new ThumbnailViewer(display);
				viewer.create();
			}
			if (folder != null && !folder.isEmpty()) {
				viewer.load(new File(folder), false);
			}
		});
	}

	/* ---------------------------------------------------------------- the window */

	private void create() {
		sizeIndex = Math.max(0, Arrays.asList("small", "medium", "large").indexOf(prefs.get(PREF_SIZE, "medium")));
		recursive = prefs.getBoolean(PREF_RECURSIVE, false);
		int inARow = prefs.getInt(PREF_ROW, 0);

		shell = new Shell(display, SWT.SHELL_TRIM);
		shell.setText("Thumbnails");
		shell.setData(this);
		/*
		 * An application may show the controls of the window in a view of its own (e.g. a view of an
		 * Eclipse workbench): the name of the view, the command which opens the window.
		 */
		shell.setData(DOCKABLE, "Thumbnails");
		shell.setData(DOCKABLE + ".command", "Thumbnail Viewer...");
		/*
		 * The main colour of the SVG icons of the tool bar (each tool item has its SVG text as
		 * data "swtimagej.icon.svg"): an application which shows the controls in a view of its own
		 * can replace it by the icon colour of its theme.
		 */
		shell.setData("swtimagej.icon.accent", ICON_ACCENT);
		if (!IJ.isMacOSX() && IJ.getInstance() != null) {
			try {
				shell.setImage(IJ.getInstance().getShell().getImage());
			} catch (RuntimeException | LinkageError e) {
				/* Without the icon */
			}
		}
		GridLayout layout = new GridLayout(1, false);
		layout.marginWidth = layout.marginHeight = 0;
		layout.verticalSpacing = 2;
		shell.setLayout(layout);

		ToolBar bar = new ToolBar(shell, SWT.FLAT | SWT.WRAP | SWT.RIGHT);
		bar.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
		ToolItem open = item(bar, SWT.PUSH, "Open...", "Open a folder", "open");
		open.addListener(SWT.Selection, e -> chooseFolder());
		refreshItem = item(bar, SWT.PUSH, "Refresh", "Refresh: list the folder again and reload the thumbnails (from the cache)", "refresh");
		refreshItem.addListener(SWT.Selection, e -> refresh());
		recursiveItem = item(bar, SWT.CHECK, "Sub-folders", "Sub-folders: also the images of the sub-folders (with a header for each folder)", "subfolders");
		recursiveItem.setSelection(recursive);
		recursiveItem.addListener(SWT.Selection, e -> {
			recursive = recursiveItem.getSelection();
			prefs.putBoolean(PREF_RECURSIVE, recursive);
			if (folder != null) {
				load(folder, false);
			}
		});
		new ToolItem(bar, SWT.SEPARATOR);
		for (int i = 0; i < SIZES.length; i++) {
			int index = i;
			sizeItems[i] = item(bar, SWT.RADIO, SIZES[i], SIZES[i] + " thumbnails (" + SIZE_POINTS[i] + " points)", SIZES[i].toLowerCase());
			sizeItems[i].setSelection(i == sizeIndex);
			sizeItems[i].addListener(SWT.Selection, e -> {
				if (sizeItems[index].getSelection() && sizeIndex != index) {
					sizeIndex = index;
					prefs.put(PREF_SIZE, SIZES[index].toLowerCase());
					reload();
				}
			});
		}
		new ToolItem(bar, SWT.SEPARATOR);
		Combo row = combo(bar, "Images in a row");
		int selected = 0;
		for (int i = 0; i < IN_A_ROW.length; i++) {
			row.add(IN_A_ROW[i] == 0 ? "Fit width" : IN_A_ROW[i] + " in a row");
			if (IN_A_ROW[i] == inARow) {
				selected = i;
			}
		}
		row.select(selected);
		row.addListener(SWT.Selection, e -> {
			int n = IN_A_ROW[Math.max(0, row.getSelectionIndex())];
			prefs.putInt(PREF_ROW, n);
			grid.setColumns(n);
		});
		fitCombo(bar, row);
		Combo zoom = combo(bar, "Zoom of the thumbnails");
		for (double z : ZOOM) {
			zoom.add(Math.round(z * 100) + "%");
		}
		zoom.select(2);
		zoom.addListener(SWT.Selection, e -> grid.setZoom(ZOOM[Math.max(0, zoom.getSelectionIndex())]));
		fitCombo(bar, zoom);
		new ToolItem(bar, SWT.SEPARATOR);
		ToolItem overviewItem = item(bar, SWT.CHECK, "Overview", "Overview: show all thumbnails at the right (click or drag to scroll)", "overview");
		overviewItem.setSelection(true);
		overviewItem.addListener(SWT.Selection, e -> showOverview(overviewItem.getSelection()));
		ToolItem prefsItem = item(bar, SWT.PUSH, "Open With...", "Open With: which reader opens and previews a file type (ImageJ, Bio-Formats, Zarr / Pyramid)", "openwith");
		prefsItem.addListener(SWT.Selection, e -> OpenWithDialog.open(shell));

		Composite content = new Composite(shell, SWT.BORDER);
		content.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
		content.setLayout(new FillLayout());
		sash = new SashForm(content, SWT.HORIZONTAL);
		grid = new ThumbnailGrid(sash);
		grid.setColumns(inARow);
		grid.setOpenListener(item -> {
			if (!item.file.exists()) {
				grid.removeDeleted(item);
				return;
			}
			openFile(item.file);
		});
		grid.setFolderListener(item -> {
			if (!item.file.exists()) {
				grid.removeDeleted(item);
				return;
			}
			Program.launch(item.file.getParent());
		});
		createOverview();
		sash.setWeights(new int[] { 3, 1 });

		status = new Label(shell, SWT.NONE);
		status.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
		status.setText("Open a folder   |   " + ImageReaders.describeReaders());

		/* Closing the window ends a running load */
		shell.addListener(SWT.Dispose, e -> loadId.incrementAndGet());
		display.setData(SHELL_KEY, shell);
		shell.setSize(1000, 700);
		shell.open();
	}

	/* A tool item with the SVG icon (the text if the icon cannot be loaded) */
	private ToolItem item(ToolBar bar, int style, String text, String tip, String icon) {
		ToolItem item = new ToolItem(bar, style);
		Image image = icon(icon);
		if (image != null) {
			item.setImage(image);
			String svg = iconSvg(icon);
			if (svg != null) {
				item.setData("swtimagej.icon.svg", svg);
			}
		} else {
			item.setText(text);
		}
		item.setToolTipText(tip);
		return item;
	}

	/*
	 * An icon of the folder icons of the jar (SVG, sharp in each zoom of the display: SWT rasterizes
	 * it), null if SWT cannot read SVG. Disposed with the window.
	 */
	private Image icon(String name) {
		try (InputStream in = ThumbnailViewer.class.getResourceAsStream("icons/" + name + ".svg")) {
			if (in == null) {
				return null;
			}
			Image image = new Image(display, in);
			shell.addListener(SWT.Dispose, e -> image.dispose());
			return image;
		} catch (IOException | RuntimeException | LinkageError e) {
			return null;
		}
	}

	/* The main colours of the icons, blue and the yellow of the folders (see the data "swtimagej.icon.accent" of the shell) */
	private static final String ICON_ACCENT = "#4a90d9,#f2c14e";

	/* The SVG text of an icon (null if not found) */
	private static String iconSvg(String name) {
		try (InputStream in = ThumbnailViewer.class.getResourceAsStream("icons/" + name + ".svg")) {
			return in == null ? null : new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
		} catch (IOException e) {
			return null;
		}
	}

	private static Combo combo(ToolBar bar, String tip) {
		Combo combo = new Combo(bar, SWT.READ_ONLY);
		combo.setToolTipText(tip);
		return combo;
	}

	private static void fitCombo(ToolBar bar, Combo combo) {
		ToolItem item = new ToolItem(bar, SWT.SEPARATOR);
		combo.pack();
		item.setWidth(combo.getSize().x);
		item.setControl(combo);
	}

	/* The overview of all thumbnails: a click or drag scrolls the grid, the wheel and keys the overview */
	private void createOverview() {
		overview = new Canvas(sash, SWT.BORDER | SWT.DOUBLE_BUFFERED);
		overview.addListener(SWT.Paint, ThumbnailGrid.guard("Overview painting", e -> grid.paintOverview(e.gc, overview.getClientArea())));
		overview.addListener(SWT.MouseDown, e -> {
			if (e.button != 1) {
				return;
			}
			overview.setFocus();
			grid.setOverviewDragging(true);
			grid.scrollFromOverview(overview.getClientArea(), e.x, e.y);
		});
		overview.addListener(SWT.MouseMove, e -> {
			if ((e.stateMask & SWT.BUTTON1) != 0) {
				grid.scrollFromOverview(overview.getClientArea(), e.x, e.y);
			}
		});
		overview.addListener(SWT.MouseUp, e -> {
			if (e.button == 1) {
				grid.setOverviewDragging(false);
				grid.setOverviewFrozen();
			}
		});
		overview.addListener(SWT.MouseWheel, e -> {
			if (grid.scrollOverview(overview.getClientArea(), -e.count * 15)) {
				overview.redraw();
			}
		});
		overview.addListener(SWT.KeyDown, e -> {
			Rectangle area = overview.getClientArea();
			double d = switch (e.keyCode) {
				case SWT.ARROW_DOWN -> 30;
				case SWT.ARROW_UP -> -30;
				case SWT.PAGE_DOWN -> area.height - 30;
				case SWT.PAGE_UP -> -(area.height - 30);
				case SWT.HOME -> -1e9;
				case SWT.END -> 1e9;
				default -> 0;
			};
			if (d != 0 && grid.scrollOverview(area, d)) {
				overview.redraw();
			}
		});
		/* The arrow keys would move the focus to other controls */
		overview.addListener(SWT.Traverse, e -> {
			if (e.detail == SWT.TRAVERSE_ARROW_NEXT || e.detail == SWT.TRAVERSE_ARROW_PREVIOUS) {
				e.doit = false;
			}
		});
		grid.setViewportListener(() -> {
			if (!overview.isDisposed() && overview.isVisible()) {
				overview.redraw();
			}
		});
	}

	private void showOverview(boolean show) {
		overview.setVisible(show);
		sash.setWeights(show ? new int[] { 3, 1 } : new int[] { 1, 0 });
		if (show) {
			overview.redraw();
		}
	}

	private void setStatus(String text) {
		if (status != null && !status.isDisposed()) {
			status.setText(text);
		}
	}

	/* ---------------------------------------------------------------- loading */

	private void chooseFolder() {
		DirectoryDialog dialog = new DirectoryDialog(shell);
		dialog.setMessage("Choose a folder");
		dialog.setFilterPath(folder != null ? folder.getPath() : prefs.get(PREF_FOLDER, ""));
		String path = dialog.open();
		if (path != null) {
			load(new File(path), false);
		}
	}

	/** Lists the folder again (new and deleted files) and reloads the thumbnails from the cache. */
	private void refresh() {
		if (folder == null) {
			return;
		}
		if (!folder.isDirectory()) {
			setStatus(folder + ": the folder does not exist anymore");
			return;
		}
		load(folder, true);
	}

	/* Loads the displayed files again (another size) */
	private void reload() {
		if (files == null || files.length == 0) {
			return;
		}
		List<File> existing = new ArrayList<File>(files.length);
		for (File f : files) {
			if (f.exists()) {
				existing.add(f);
			}
		}
		keepPosition = false;
		startLoading(existing.toArray(new File[0]));
	}

	/* Lists the folder in the background and loads the thumbnails (UI thread) */
	private void load(File dir, boolean keep) {
		folder = dir;
		prefs.put(PREF_FOLDER, dir.getPath());
		shell.setText("Thumbnails - " + dir.getPath());
		keepPosition = keep;
		final int id = loadId.incrementAndGet();
		final boolean rec = recursive;
		setStatus("Listing " + dir + " ...");
		Thread t = new Thread(() -> {
			List<File> list = rec ? listRecursive(dir) : list(dir);
			display.asyncExec(() -> {
				if (shell.isDisposed() || loadId.get() != id) {
					return;
				}
				List<File> shown = list;
				if (list.size() > MANY) {
					MessageBox box = new MessageBox(shell, SWT.ICON_QUESTION | SWT.YES | SWT.NO);
					box.setText("Thumbnails");
					box.setMessage(list.size() + " images were found.\nShow only the first " + MANY + "?");
					if (box.open() == SWT.YES) {
						shown = list.subList(0, MANY);
					}
				}
				startLoading(shown.toArray(new File[0]));
			});
		}, "Thumbnails: listing");
		t.setDaemon(true);
		t.start();
	}

	/* The files and folders (e.g. Zarr) of the folder which a reader can read */
	static List<File> list(File dir) {
		File[] children = dir.listFiles(f -> !f.isHidden() && ImageReaders.isListed(f));
		if (children == null) {
			return new ArrayList<File>();
		}
		Arrays.sort(children);
		return new ArrayList<File>(Arrays.asList(children));
	}

	/*
	 * All readable files and folders of the folder and its sub-folders, depth first: the files of a
	 * folder, then its sub-folders (sorted by name). A readable folder (e.g. a Zarr image) and links
	 * to folders are not searched.
	 */
	static List<File> listRecursive(File dir) {
		List<File> out = new ArrayList<File>();
		ArrayDeque<File> todo = new ArrayDeque<File>();
		todo.push(dir);
		while (!todo.isEmpty()) {
			File[] children = todo.pop().listFiles();
			if (children == null) {
				continue;
			}
			Arrays.sort(children);
			List<File> folders = new ArrayList<File>();
			for (File f : children) {
				if (f.isHidden()) {
					continue;
				}
				if (ImageReaders.isListed(f)) {
					out.add(f);
				} else if (f.isDirectory() && !java.nio.file.Files.isSymbolicLink(f.toPath())) {
					folders.add(f);
				}
			}
			for (int i = folders.size() - 1; i >= 0; i--) {
				todo.push(folders.get(i));
			}
		}
		return out;
	}

	/* Shows the files and loads their thumbnails in parallel (UI thread) */
	private void startLoading(File[] list) {
		final int id = loadId.incrementAndGet();
		final boolean keep = keepPosition;
		keepPosition = false;
		files = list;
		/* ImageJ is initialized in the UI thread before the loader threads use it */
		new Opener();
		/* Thumbnails have device pixels, so that they are sharp on a high resolution display */
		int points = SIZE_POINTS[sizeIndex];
		int pixels = (int) Math.round(points * Math.max(1, grid.getMonitor().getZoom() / 100.0));
		final int generation = grid.setFiles(list, points, pixels, keep);
		final ThumbnailGrid.Item[] items = grid.getItems();
		final ThumbnailLoader loader = new ThumbnailLoader(pixels, null);
		grid.setReloader(loader::load);
		refreshItem.setEnabled(false);
		setStatus(list.length == 0 ? "No images in " + folder : "Loading " + list.length + " images ...");
		if (list.length == 0) {
			refreshItem.setEnabled(true);
			return;
		}
		Thread t = new Thread(() -> loadAll(id, generation, items, loader), "Thumbnails: loading");
		t.setDaemon(true);
		t.start();
	}

	private void loadAll(int id, int generation, ThumbnailGrid.Item[] items, ThumbnailLoader loader) {
		ThumbnailCache.prune();
		int threads = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() - 1));
		ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
			Thread t = new Thread(r, "Thumbnail loader");
			t.setDaemon(true);
			t.setPriority(Thread.NORM_PRIORITY - 1);
			return t;
		});
		AtomicInteger done = new AtomicInteger();
		for (ThumbnailGrid.Item item : items) {
			pool.execute(() -> {
				if (loadId.get() != id) {
					return;
				}
				/* A file which has been deleted meanwhile is removed */
				if (!item.file.exists()) {
					display.asyncExec(() -> {
						if (!grid.isDisposed() && loadId.get() == id) {
							grid.removeDeleted(item);
						}
					});
				} else {
					ThumbData data = loader.load(item.file);
					if (loadId.get() == id) {
						grid.setData(generation, item, data);
					}
				}
				done.incrementAndGet();
			});
		}
		pool.shutdown();
		try {
			while (!pool.awaitTermination(250, TimeUnit.MILLISECONDS)) {
				if (loadId.get() != id) {
					pool.shutdownNow();
				}
				int n = done.get();
				display.asyncExec(() -> {
					if (loadId.get() == id) {
						setStatus("Loading: " + n + " of " + items.length);
					}
				});
			}
		} catch (InterruptedException e) {
			pool.shutdownNow();
			Thread.currentThread().interrupt();
		}
		display.asyncExec(() -> {
			if (shell.isDisposed() || loadId.get() != id) {
				return;
			}
			refreshItem.setEnabled(true);
			setStatus(items.length + (items.length == 1 ? " image" : " images") + " in " + folder + (recursive ? " and its sub-folders" : "") + "   |   "
					+ ImageReaders.describeReaders());
		});
	}

	/* ---------------------------------------------------------------- opening */

	/*
	 * Opens the file with ImageJ or the reader of a plugin (the preferred one, or the dialog asks if
	 * several can read it). A LUT is applied to the current image.
	 */
	private void openFile(File f) {
		List<ImageReaders.Reader> readers = ImageReaders.readers(f);
		/* A file which ImageJ cannot read (e.g. a CMYK JPEG, an unsupported TIFF compression) */
		if (readers.contains(ImageReaders.IMAGEJ) && !ImageReaders.imageJCanRead(f)) {
			if (readers.size() == 1) {
				MessageBox box = new MessageBox(shell, SWT.ICON_INFORMATION | SWT.OK);
				box.setText("Thumbnails");
				box.setMessage("ImageJ cannot read this file (e.g. a CMYK JPEG, a too large JPEG or an unsupported TIFF compression):\n" + f
						+ "\n\nThe plugins Bio-Formats (SWT) or Zarr Reader (SWT) can read many of these files.");
				box.open();
				return;
			}
			readers.remove(ImageReaders.IMAGEJ);
		}
		ImageReaders.Reader preferred = readers.size() > 1 ? ImageReaders.preferred(f, readers) : null;
		ImageReaders.Reader reader = readers.isEmpty() ? ImageReaders.IMAGEJ
				: readers.size() == 1 ? readers.get(0) : preferred != null ? preferred : ReaderDialog.choose(shell, f, readers);
		if (reader == null) {
			return;
		}
		if (reader != ImageReaders.IMAGEJ) {
			try {
				reader.open(f);
			} catch (Exception | LinkageError e) {
				MessageBox box = new MessageBox(shell, SWT.ICON_ERROR | SWT.OK);
				box.setText(reader.name());
				box.setMessage("The file cannot be opened:\n" + f + "\n\n" + e);
				box.open();
			}
			return;
		}
		String path = f.getPath();
		Thread t = new Thread(() -> {
			if (path.toLowerCase().endsWith(".lut")) {
				ImagePlus current = WindowManager.getCurrentImage();
				LUT lut = Opener.openLut(path);
				if (current != null && lut != null && !current.isRGB()) {
					current.setLut(lut);
				} else if (current == null) {
					IJ.showStatus("A LUT is applied to the current image (no image is open)");
				}
			} else {
				new Opener().open(path);
			}
		}, "Thumbnails: opening");
		t.start();
	}
}
