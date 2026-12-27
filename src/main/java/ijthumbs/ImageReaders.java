// SPDX-License-Identifier: EPL-2.0
package ijthumbs;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import ij.CompositeImage;
import ij.IJ;
import ij.ImagePlus;
import ij.ImageStack;
import ij.io.Opener;
import ij.process.ColorProcessor;
import ij.process.ImageProcessor;

/**
 * The readers of the thumbnail view: ImageJ (SWTImageJ), and if they are installed the
 * Zarr/pyramid plugin (Zarr, OME-Zarr, slides, FITS, ASDF, large JPEGs) and the Bio-Formats
 * plugin. Other readers (e.g. GDAL) can be added by an application with {@link #register(Reader)}. The thumbnail is created by
 * the first reader which can read the file, a double click asks which reader opens the
 * file if several can read it.
 */
public final class ImageReaders {

	/** A reader of image files for the thumbnail view. */
	public interface Reader {

		/** The name shown in the dialog (e.g. "GDAL"). */
		String name();

		/** A short description for the dialog (e.g. "georeferenced, as calibrated image"). */
		default String description() {
			return "";
		}

		/** True if the reader is installed (e.g. the plugin and its library). */
		default boolean isAvailable() {
			return true;
		}

		/**
		 * True if the reader may read the file or folder (called for each listed file:
		 * should be fast, e.g. by the file extension). A folder is listed if a reader
		 * accepts it.
		 */
		boolean accepts(File file);

		/** A small image of the file (not shown), at least size pixels wide or high if possible. */
		ImagePlus thumbnail(File file, int size) throws Exception;

		/** Opens and shows the file (called in the UI thread: long work in a job or a plugin). */
		void open(File file) throws Exception;
	}

	private static final List<Reader> registered = new CopyOnWriteArrayList<Reader>();

	private ImageReaders() {
	}

	/** Adds a reader (after the plugins of SWTImageJ). */
	public static void register(Reader reader) {
		registered.add(reader);
	}

	public static void unregister(Reader reader) {
		registered.remove(reader);
	}

	/*
	 * The order of the thumbnails: the pyramid plugin (e.g. FITS with its reader), ImageJ, the
	 * registered readers (GDAL), Bio-Formats
	 */
	private static List<Reader> all() {
		List<Reader> list = new ArrayList<Reader>();
		list.add(PYRAMID);
		list.add(IMAGEJ);
		list.addAll(registered);
		list.addAll(shared());
		list.add(BIOFORMATS);
		return list;
	}

	/**
	 * The key of the list of the readers of an application in the system properties (a
	 * java.util.List of objects): they need no class of this plugin and stay registered if the
	 * plugins are loaded again (Refresh Menus). A reader object has the public methods of
	 * {@link Reader} (String name(), String description(), boolean isAvailable(), boolean
	 * accepts(File), ImagePlus thumbnail(File, int), void open(File)), description and isAvailable
	 * are optional.
	 */
	public static final String SHARED_READERS = "ijthumbs.readers";

	/* The adapters of the shared reader objects */
	private static final Map<Object, Reader> adapters = java.util.Collections.synchronizedMap(new java.util.IdentityHashMap<Object, Reader>());

	private static List<Reader> shared() {
		Object value = System.getProperties().get(SHARED_READERS);
		if (!(value instanceof List<?> objects)) {
			return List.of();
		}
		List<Reader> list = new ArrayList<Reader>();
		for (Object o : objects.toArray()) {
			if (o instanceof Reader r) {
				list.add(r);
			} else if (o != null) {
				list.add(adapters.computeIfAbsent(o, SharedReader::new));
			}
		}
		return list;
	}

	/* A reader object of an application, called by reflection */
	private static final class SharedReader implements Reader {

		private final Object target;
		private final String name;

		SharedReader(Object target) {
			this.target = target;
			Object n = call("name");
			this.name = n == null ? target.getClass().getSimpleName() : n.toString();
		}

		private Object call(String method, Object... args) {
			Class<?>[] types = new Class<?>[args.length];
			for (int i = 0; i < args.length; i++) {
				types[i] = args[i] instanceof Integer ? int.class : args[i].getClass();
			}
			try {
				java.lang.reflect.Method m = target.getClass().getMethod(method, types);
				return m.invoke(target, args);
			} catch (java.lang.reflect.InvocationTargetException e) {
				Throwable cause = e.getCause();
				throw cause instanceof RuntimeException re ? re : new IllegalStateException(cause);
			} catch (ReflectiveOperationException e) {
				return null;
			}
		}

		@Override
		public String name() {
			return name;
		}

		@Override
		public String description() {
			Object d = call("description");
			return d == null ? "" : d.toString();
		}

		@Override
		public boolean isAvailable() {
			Object a = call("isAvailable");
			return a == null || Boolean.TRUE.equals(a);
		}

		@Override
		public boolean accepts(File file) {
			return Boolean.TRUE.equals(call("accepts", file));
		}

		@Override
		public ImagePlus thumbnail(File file, int size) {
			Object imp = call("thumbnail", file, size);
			return imp instanceof ImagePlus i ? i : null;
		}

		@Override
		public void open(File file) {
			call("open", file);
		}
	}

	/**
	 * The available readers of the file, in the order in which they create the thumbnail
	 * (the reader of the preferences first).
	 */
	public static List<Reader> readers(File file) {
		List<Reader> list = new ArrayList<Reader>();
		for (Reader r : all()) {
			try {
				if (r.isAvailable() && r.accepts(file)) {
					list.add(r);
				}
			} catch (RuntimeException | LinkageError e) {
				/* A reader which fails is not used! */
			}
		}
		if (list.size() > 1) {
			Reader p = preferred(file, list);
			if (p != null) {
				list.remove(p);
				list.add(0, p);
			}
		}
		return list;
	}

	/* ------------------- The reader of a file type (preferences) ------------------- */

	/** The preferences of the readers: key "READER" + file type (e.g. ".tif", ".tif.geo"), value the name of a reader or "" (ask). */
	static java.util.prefs.Preferences preferences() {
		return java.util.prefs.Preferences.userNodeForPackage(ImageReaders.class).node("readers");
	}

	/** The file type of the preferences: the extension, ".geo" added for a GeoTIFF (e.g. ".tif.geo"). */
	public static String fileType(File file) {
		String ext = file.isDirectory() && file.getName().toLowerCase(Locale.ROOT).endsWith(".zarr") ? ".zarr" : extension(file);
		return isTiff(file) && isGeoTiff(file) ? ext + ".geo" : ext;
	}

	/** The name of the reader of the file type in the preferences, or "" (ask). */
	public static String getPreferred(String fileType) {
		return preferences().get(fileType, "");
	}

	/** Sets the reader of the file type ("" or null: ask which reader opens the file). */
	public static void setPreferred(String fileType, String reader) {
		if (reader == null || reader.isEmpty()) {
			preferences().remove(fileType);
		} else {
			preferences().put(fileType, reader);
		}
		try {
			preferences().flush();
		} catch (java.util.prefs.BackingStoreException e) {
		}
	}

	/** The reader of the preferences for the file if it is one of the readers, else null (ask). */
	public static Reader preferred(File file, List<Reader> readers) {
		String ext = extension(file);
		java.util.prefs.Preferences prefs = preferences();
		String name = prefs.get(ext, "");
		/* A GeoTIFF has its own setting (the header is only read if a TIFF setting exists) */
		if (isTiff(file)) {
			String geo = prefs.get(ext + ".geo", "");
			if ((!name.isEmpty() || !geo.isEmpty()) && isGeoTiff(file)) {
				name = geo;
			}
		}
		if (name.isEmpty()) {
			return null;
		}
		for (Reader r : readers) {
			if (r.name().equals(name)) {
				return r;
			}
		}
		return null;
	}

	/** The names of all readers (also if they are not installed). */
	public static List<String> readerNames() {
		List<String> names = new ArrayList<String>();
		for (Reader r : all()) {
			names.add(r.name());
		}
		return names;
	}

	/** True if a reader may read the file or folder (for the directory listing). */
	public static boolean isListed(File file) {
		return !readers(file).isEmpty();
	}

	/** The extension of a file name in lower case with the dot ("" if none). */
	static String extension(File file) {
		String name = file.getName().toLowerCase(Locale.ROOT);
		int dot = name.lastIndexOf('.');
		return dot >= 0 ? name.substring(dot) : "";
	}

	/** The class from the class loader of the ImageJ plugins, or null. */
	static Class<?> pluginClass(String name) {
		ClassLoader loader = IJ.getClassLoader();
		synchronized (classes) {
			/* A new class loader of the plugins (e.g. a plugin has been installed)! */
			if (loader != classLoader) {
				classes.clear();
				classLoader = loader;
				bioFormatsSuffixes = null;
				bioFormatsClasses = null;
			}
			if (classes.containsKey(name)) {
				return classes.get(name).orElse(null);
			}
		}
		Class<?> c;
		try {
			c = loader.loadClass(name);
		} catch (Throwable e) {
			c = null;
		}
		synchronized (classes) {
			classes.put(name, java.util.Optional.ofNullable(c));
		}
		return c;
	}

	/* The classes of the plugins which have been looked up (empty: not installed) */
	private static final java.util.Map<String, java.util.Optional<Class<?>>> classes = new java.util.HashMap<String, java.util.Optional<Class<?>>>();
	private static ClassLoader classLoader;

	/* ------------------------------ ImageJ ------------------------------ */

	/* The files of ImageJ (the icons of txt, roi and lut are created by ThumbnailLoader)! */
	private static final Set<String> IMAGEJ_TYPES = new HashSet<String>(Arrays.asList(".jpeg", ".jpg", ".png", ".gif", ".bmp", ".tif", ".tiff",
			".zip", ".pnm", ".pgm", ".ppm", ".pbm", ".dcm", ".dicom", ".txt", ".roi", ".avi", ".lut", ".fits", ".fit", ".fts"));

	/** ImageJ: the thumbnails are created by ThumbnailLoader. */
	static final Reader IMAGEJ = new Reader() {

		@Override
		public String name() {
			return "ImageJ";
		}

		@Override
		public String description() {
			return "the reader of ImageJ (File > Open)";
		}

		@Override
		public boolean accepts(File file) {
			/* A slide or tiled TIFF is read by the pyramid plugin (if installed)! */
			return !file.isDirectory() && IMAGEJ_TYPES.contains(extension(file)) && !(isTiff(file) && PYRAMID.isAvailable() && isSlide(file));
		}

		@Override
		public ImagePlus thumbnail(File file, int size) {
			throw new UnsupportedOperationException("ThumbnailLoader");
		}

		@Override
		public void open(File file) {
			throw new UnsupportedOperationException("ThumbnailViewer");
		}
	};

	/**
	 * False if ImageJ cannot read the TIFF (e.g. tiled, old-style JPEG, CCITT, 4 bits): the
	 * TIFF decoder of ImageJ reads the header without the error dialog of the Opener. True for
	 * other files.
	 */
	public static boolean imageJCanRead(File file) {
		String e = extension(file);
		if (e.equals(".jpg") || e.equals(".jpeg")) {
			/* Not a CMYK JPEG and not one with 2^31 or more pixels (ImageJ shows an error)! */
			long[] h = jpegHeader(file);
			return h == null || h[2] != 4 && h[0] * h[1] < Integer.MAX_VALUE;
		}
		if (e.equals(".fits") || e.equals(".fit") || e.equals(".fts")) {
			/* ImageJ reads BITPIX 8, 16, 32, -32 and -64 (else it shows an error, e.g. 64-bit integers)! */
			int bitpix = fitsBitpix(file);
			return bitpix == 8 || bitpix == 16 || bitpix == 32 || bitpix == -32 || bitpix == -64;
		}
		if (!e.equals(".tif") && !e.equals(".tiff")) {
			return true;
		}
		/* A tiled TIFF or BigTIFF: the Opener hands it to the slide reader and shows an error if that can't read it, also in silent mode! */
		if (isSlide(file)) {
			return false;
		}
		try {
			ij.io.FileInfo[] info = new ij.io.TiffDecoder(file.getParent() + File.separator, file.getName()).getTiffInfo();
			/* The decoder may describe a TIFF it can't read without the size */
			return info != null && info.length > 0 && info[0].width > 0 && info[0].height > 0 && info[0].compression != ij.io.FileInfo.COMPRESSION_UNKNOWN;
		} catch (Exception | LinkageError ex) {
			return false;
		}
	}

	/**
	 * The memory in bytes which ImageJ needs to read the image, estimated from the header (FITS,
	 * TIFF, JPEG, PNG), 0 if unknown.
	 */
	public static long estimatedBytes(File file) {
		String e = extension(file);
		try {
			switch (e) {
				case ".fits", ".fit", ".fts" -> {
					long[] h = fitsHeader(file);
					if (h == null) {
						return 0;
					}
					long n = 1;
					for (int i = 1; i < h.length; i++) {
						n *= Math.max(1, h[i]);
					}
					/* The data and the 32-bit image (ImageJ converts 64-bit data) */
					return n * (Math.abs(h[0]) / 8 + 4);
				}
				case ".tif", ".tiff" -> {
					ij.io.FileInfo[] info = new ij.io.TiffDecoder(file.getParent() + File.separator, file.getName()).getTiffInfo();
					if (info == null || info.length == 0) {
						return 0;
					}
					ij.io.FileInfo fi = info[0];
					long images = info.length > 1 ? info.length : Math.max(1, fi.nImages);
					return (long) fi.width * fi.height * images * Math.max(1, fi.getBytesPerPixel());
				}
				case ".jpg", ".jpeg" -> {
					long[] h = jpegHeader(file);
					/* The decoded image and the RGB image */
					return h == null ? 0 : h[0] * h[1] * 8;
				}
				case ".png" -> {
					try (java.io.DataInputStream in = new java.io.DataInputStream(new java.io.FileInputStream(file))) {
						in.skipNBytes(16);
						return (long) in.readInt() * in.readInt() * 8;
					}
				}
				default -> {
					return 0;
				}
			}
		} catch (IOException | RuntimeException ex) {
			return 0;
		}
	}

	/* BITPIX and NAXIS1, NAXIS2, ... of the primary header of a FITS file (null if not found) */
	static long[] fitsHeader(File file) {
		try (java.io.InputStream in = new java.io.BufferedInputStream(new java.io.FileInputStream(file))) {
			byte[] card = new byte[80];
			long bitpix = 0;
			long[] axes = null;
			for (int i = 0; i < 36 * 10; i++) {
				if (in.readNBytes(card, 0, 80) < 80) {
					return null;
				}
				String c = new String(card, java.nio.charset.StandardCharsets.US_ASCII);
				String key = c.substring(0, 8).trim();
				if (key.equals("END")) {
					break;
				}
				if (c.length() < 10 || c.charAt(8) != '=') {
					continue;
				}
				String v = c.substring(10).split("/")[0].trim();
				if (key.equals("BITPIX")) {
					bitpix = Long.parseLong(v);
				} else if (key.equals("NAXIS")) {
					axes = new long[(int) Math.min(9, Long.parseLong(v))];
				} else if (key.startsWith("NAXIS") && axes != null) {
					int k = Integer.parseInt(key.substring(5));
					if (k >= 1 && k <= axes.length) {
						axes[k - 1] = Long.parseLong(v);
					}
				}
			}
			if (bitpix == 0 || axes == null) {
				return null;
			}
			long[] out = new long[axes.length + 1];
			out[0] = bitpix;
			System.arraycopy(axes, 0, out, 1, axes.length);
			return out;
		} catch (IOException | RuntimeException e) {
			return null;
		}
	}

	/* The BITPIX of the primary header of a FITS file (0 if not found) */
	static int fitsBitpix(File file) {
		long[] h = fitsHeader(file);
		return h == null ? 0 : (int) h[0];
	}

	/**
	 * The state of the readers of plugins for the status line, e.g. "Readers: ImageJ, Zarr /
	 * Pyramid. Bio-Formats: the library bioformats_package.jar is missing in plugins/jars".
	 */
	public static String describeReaders() {
		List<String> active = new ArrayList<String>();
		List<String> notes = new ArrayList<String>();
		for (Reader r : all()) {
			boolean available;
			try {
				available = r.isAvailable();
			} catch (RuntimeException | LinkageError e) {
				available = false;
			}
			if (available) {
				active.add(r.name());
			} else if (r == BIOFORMATS && pluginClass("bfswt.BioFormatsSWT") != null) {
				notes.add("Bio-Formats: bioformats_package.jar is missing in plugins/jars");
			} else if (r == PYRAMID && pluginClass("zarrswt.Zarr_Reader") != null) {
				notes.add("Zarr Reader: the installed version has no previews (update it)");
			}
		}
		return "Readers: " + String.join(", ", active) + (notes.isEmpty() ? "" : ". " + String.join(". ", notes));
	}

	/* The width, height and components of a JPEG (its frame header), null if not found */
	static long[] jpegHeader(File file) {
		try (java.io.DataInputStream in = new java.io.DataInputStream(new java.io.BufferedInputStream(new java.io.FileInputStream(file), 1 << 16))) {
			if (in.readUnsignedShort() != 0xFFD8) {
				return null;
			}
			for (int n = 0; n < 1000; n++) {
				int marker = in.readUnsignedShort();
				while ((marker & 0xFF) == 0xFF) {
					marker = (marker << 8 | in.readUnsignedByte()) & 0xFFFF;
				}
				if (marker < 0xFF00 || marker == 0xFFDA) {
					return null;
				}
				int len = in.readUnsignedShort();
				/* SOF0 to SOF15 without DHT, JPG and DAC */
				if (marker >= 0xFFC0 && marker <= 0xFFCF && marker != 0xFFC4 && marker != 0xFFC8 && marker != 0xFFCC) {
					in.readUnsignedByte();
					long h = in.readUnsignedShort(), w = in.readUnsignedShort();
					return new long[] { w, h, in.readUnsignedByte() };
				}
				in.skipNBytes(len - 2);
			}
		} catch (java.io.IOException e) {
			return null;
		}
		return null;
	}

	/* A slide, BigTIFF or tiled TIFF, which the TIFF reader of ImageJ cannot read */
	static boolean isSlide(File file) {
		try {
			return Opener.isSlide(file.getPath());
		} catch (LinkageError e) {
			return false;
		}
	}

	static boolean isTiff(File file) {
		String e = extension(file);
		return e.equals(".tif") || e.equals(".tiff") || e.equals(".btf") || e.equals(".tf8");
	}

	/* ------------------- The Zarr/pyramid plugin (zarrswt.Preview) ------------------- */

	private static final String PREVIEW = "zarrswt.Preview";

	/** The Zarr/pyramid plugin: Zarr, OME-Zarr, slides and tiled TIFFs, FITS, ASDF. */
	static final Reader PYRAMID = new Reader() {

		@Override
		public String name() {
			return "Zarr / Pyramid";
		}

		@Override
		public String description() {
			return "a resolution level, with the pyramid view (large images)";
		}

		@Override
		public boolean isAvailable() {
			return pluginClass(PREVIEW) != null;
		}

		@Override
		public boolean accepts(File file) {
			try {
				return (Boolean) pluginClass(PREVIEW).getMethod("accepts", String.class).invoke(null, file.getPath());
			} catch (ReflectiveOperationException e) {
				return false;
			}
		}

		@Override
		public ImagePlus thumbnail(File file, int size) throws Exception {
			return (ImagePlus) invoke(pluginClass(PREVIEW).getMethod("thumbnail", String.class, int.class), file.getPath(), size);
		}

		@Override
		public void open(File file) throws Exception {
			Method m = pluginClass(PREVIEW).getMethod("open", String.class);
			/* Like a command of the menu: not in the UI thread (the dialog of the levels, reading)! */
			new Thread(() -> {
				try {
					invoke(m, file.getPath());
				} catch (Exception | LinkageError e) {
					IJ.error(name(), "The file cannot be opened:\n" + file + "\n \n" + e);
				}
			}, "Open " + file.getName()).start();
		}
	};

	/* The exception of the method, not the InvocationTargetException */
	static Object invoke(Method m, Object... args) throws Exception {
		try {
			return m.invoke(null, args);
		} catch (java.lang.reflect.InvocationTargetException e) {
			Throwable t = e.getCause();
			if (t instanceof Exception ex) {
				throw ex;
			}
			if (t instanceof Error err) {
				throw err;
			}
			throw e;
		}
	}

	/* ------------------------- Bio-Formats (with its SWT plugin) ------------------------- */

	/* No previews of files which are not images */
	private static final Set<String> NOT_IMAGES = new HashSet<String>(Arrays.asList("txt", "xml", "htm", "html", "csv", "log", "ini", "cfg",
			"json", "zip", "roi", "lut", "tar", "gz", "md", "pdf", "java", "r", "py", "js"));

	private static volatile Set<String> bioFormatsSuffixes;

	private static volatile Object bioFormatsClasses;

	/*
	 * A reader of Bio-Formats (loci.formats.ImageReader): the list of the readers is
	 * read once, the log of Bio-Formats only shows warnings!
	 */
	private static Object bioFormatsReader() throws Exception {
		Class<?> c = pluginClass("loci.formats.ImageReader");
		Object classes = bioFormatsClasses;
		if (classes == null) {
			try {
				pluginClass("loci.common.DebugTools").getMethod("setRootLevel", String.class).invoke(null, "WARN");
			} catch (Exception | LinkageError e) {
			}
			classes = c.getMethod("getDefaultReaderClasses").invoke(null);
			bioFormatsClasses = classes;
		}
		return c.getConstructor(pluginClass("loci.formats.ClassList")).newInstance(classes);
	}

	/* The suffixes of Bio-Formats (ImageReader.getSuffixes()) without the files which are not images */
	private static Set<String> bioFormatsSuffixes() {
		Set<String> s = bioFormatsSuffixes;
		if (s == null) {
			s = new HashSet<String>();
			try {
				Object reader = bioFormatsReader();
				for (String suffix : (String[]) reader.getClass().getMethod("getSuffixes").invoke(reader)) {
					String lower = suffix.toLowerCase(Locale.ROOT);
					if (!NOT_IMAGES.contains(lower)) {
						s.add("." + lower);
					}
				}
			} catch (Throwable e) {
			}
			bioFormatsSuffixes = s;
		}
		return s;
	}

	/** Bio-Formats: if the SWT plugin and Bio-Formats (bioformats_package.jar) are installed. */
	static final Reader BIOFORMATS = new Reader() {

		@Override
		public String name() {
			return "Bio-Formats";
		}

		@Override
		public String description() {
			return "all planes, channels and the metadata (the first series)";
		}

		@Override
		public boolean isAvailable() {
			return pluginClass("bfswt.BioFormatsSWT") != null && pluginClass("loci.plugins.util.ImageProcessorReader") != null;
		}

		@Override
		public boolean accepts(File file) {
			String name = file.getName().toLowerCase(Locale.ROOT);
			if (file.isDirectory()) {
				return false;
			}
			for (String suffix : bioFormatsSuffixes()) {
				if (name.endsWith(suffix)) {
					return true;
				}
			}
			return false;
		}

		@Override
		public ImagePlus thumbnail(File file, int size) throws Exception {
			return bioFormatsThumbnail(file, size);
		}

		@Override
		public void open(File file) {
			String path = file.getPath();
			/* The importer of the SWT plugin in a job (no file dialog): the options of a macro */
			new Thread(() -> IJ.run("Bio-Formats (SWT)...", "open=[" + path + "] autoscale color_mode=Default view=Hyperstack stack_order=XYCZT"),
					"Bio-Formats open").start();
		}
	};

	/*
	 * A thumbnail read with Bio-Formats (loci.plugins.util.ImageProcessorReader): the coarsest
	 * resolution which is large enough, the middle z plane, up to 7 channels as a composite.
	 */
	private static ImagePlus bioFormatsThumbnail(File file, int size) throws Exception {
		Object base = bioFormatsReader();
		Class<?> iFormatReader = pluginClass("loci.formats.IFormatReader");
		Object r = pluginClass("loci.plugins.util.ImageProcessorReader").getConstructor(iFormatReader).newInstance(base);
		Class<?> c = r.getClass();
		try {
			c.getMethod("setFlattenedResolutions", boolean.class).invoke(r, false);
			c.getMethod("setId", String.class).invoke(r, file.getPath());
			int levels = (Integer) c.getMethod("getResolutionCount").invoke(r);
			Method sizeX = c.getMethod("getSizeX"), sizeY = c.getMethod("getSizeY"), setRes = c.getMethod("setResolution", int.class);
			int level = 0;
			for (int l = levels - 1; l > 0; l--) {
				setRes.invoke(r, l);
				if (Math.max((Integer) sizeX.invoke(r), (Integer) sizeY.invoke(r)) >= size) {
					level = l;
					break;
				}
			}
			setRes.invoke(r, level);
			int w = (Integer) sizeX.invoke(r), h = (Integer) sizeY.invoke(r);
			int z = (Integer) c.getMethod("getSizeZ").invoke(r) / 2;
			int channels = (Integer) c.getMethod("getEffectiveSizeC").invoke(r);
			boolean thumb = (long) w * h > (32L << 20);
			Method index = c.getMethod("getIndex", int.class, int.class, int.class);
			Method read = c.getMethod(thumb ? "openThumbProcessors" : "openProcessors", int.class);
			List<ImageProcessor> ips = new ArrayList<ImageProcessor>();
			for (int ch = 0; ch < channels && ips.size() < 7; ch++) {
				for (ImageProcessor ip : (ImageProcessor[]) read.invoke(r, index.invoke(r, z, ch, 0))) {
					ips.add(ip);
				}
			}
			String name = file.getName();
			ImagePlus imp;
			boolean rgb = (Boolean) c.getMethod("isRGB").invoke(r);
			if (ips.size() == 1) {
				imp = new ImagePlus(name, ips.get(0));
				imp.resetDisplayRange();
			} else if (rgb && ips.size() == 3 && ips.get(0).getBitDepth() == 8) {
				ColorProcessor cp = new ColorProcessor(ips.get(0).getWidth(), ips.get(0).getHeight());
				cp.setRGB((byte[]) ips.get(0).getPixels(), (byte[]) ips.get(1).getPixels(), (byte[]) ips.get(2).getPixels());
				imp = new ImagePlus(name, cp);
			} else {
				ImageStack stack = new ImageStack(ips.get(0).getWidth(), ips.get(0).getHeight());
				for (ImageProcessor ip : ips) {
					ip.resetMinAndMax();
					stack.addSlice(ip);
				}
				imp = new ImagePlus(name, stack);
				imp.setDimensions(ips.size(), 1, 1);
				CompositeImage ci = new CompositeImage(imp, IJ.COMPOSITE);
				for (int i = 1; i <= ips.size(); i++) {
					ci.setPositionWithoutUpdate(i, 1, 1);
					ci.resetDisplayRange();
				}
				imp = ci;
			}
			StringBuilder info = new StringBuilder("Bio-Formats: ").append(c.getMethod("getFormat").invoke(r)).append('\n');
			setRes.invoke(r, 0);
			info.append("Size: ").append(sizeX.invoke(r)).append(" x ").append(sizeY.invoke(r)).append(", z: ").append(c.getMethod("getSizeZ").invoke(r))
					.append(", c: ").append(c.getMethod("getSizeC").invoke(r)).append(", t: ").append(c.getMethod("getSizeT").invoke(r)).append('\n');
			info.append("Series: ").append(c.getMethod("getSeriesCount").invoke(r)).append(", resolution levels: ").append(levels).append('\n');
			imp.setProperty("Info", info.toString());
			return imp;
		} finally {
			try {
				c.getMethod("close").invoke(r);
			} catch (Exception e) {
			}
		}
	}

	/* ------------------------------ GeoTIFF ------------------------------ */

	/**
	 * True if the file is a GeoTIFF: the first image has a tag of the georeferencing
	 * (ModelPixelScale, ModelTiepoint, ModelTransformation, GeoKeyDirectory).
	 */
	public static boolean isGeoTiff(File file) {
		if (!isTiff(file)) {
			return false;
		}
		try (RandomAccessFile f = new RandomAccessFile(file, "r")) {
			byte[] h = new byte[16];
			if (f.read(h) < 16) {
				return false;
			}
			boolean little = h[0] == 'I' && h[1] == 'I';
			if (!little && !(h[0] == 'M' && h[1] == 'M')) {
				return false;
			}
			ByteOrder order = little ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN;
			ByteBuffer b = ByteBuffer.wrap(h).order(order);
			int magic = b.getShort(2) & 0xffff;
			boolean big = magic == 43;
			if (!big && magic != 42) {
				return false;
			}
			long ifd = big ? b.getLong(8) : b.getInt(4) & 0xffffffffL;
			if (ifd <= 0 || ifd >= f.length()) {
				return false;
			}
			int countSize = big ? 8 : 2, entrySize = big ? 20 : 12;
			byte[] c = new byte[countSize];
			f.seek(ifd);
			f.readFully(c);
			ByteBuffer cb = ByteBuffer.wrap(c).order(order);
			long n = big ? cb.getLong(0) : cb.getShort(0) & 0xffff;
			if (n <= 0 || n > 10000) {
				return false;
			}
			byte[] e = new byte[(int) (n * entrySize)];
			f.readFully(e);
			ByteBuffer eb = ByteBuffer.wrap(e).order(order);
			for (int i = 0; i < n; i++) {
				int tag = eb.getShort(i * entrySize) & 0xffff;
				if (tag == 33550 || tag == 33922 || tag == 34264 || tag == 34735) {
					return true;
				}
			}
			return false;
		} catch (Exception e) {
			return false;
		}
	}
}
