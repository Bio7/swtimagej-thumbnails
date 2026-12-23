# Thumbnail viewer for SWTImageJ

Shows the thumbnails of the images of a folder, optionally with its sub-folders, in
[SWTImageJ](https://github.com/eclipse-swtimagej/SWTImageJ). The thumbnails are painted into one canvas and need no
operating system resources per image, so thousands of images can be shown. They are created in parallel and cached in
memory and on disk, so a folder opens fast the second time.

Besides ImageJ, the viewer uses the readers of installed plugins:

| Plugin | Previews and opens |
|---|---|
| [Zarr Reader (SWT)](https://github.com/Bio7/swtimagej-zarr) | Zarr and OME-Zarr folders, `.zarr.zip`, slides (`.svs`, `.ndpi`, tiled and pyramid TIFFs), FITS, ASDF, JPEGs with more than 64 megapixels |
| [Bio-Formats (SWT)](https://github.com/Bio7/swtimagej-bioformats) | the formats of Bio-Formats, e.g. `.czi`, `.lif`, `.nd2`, `.lsm`, CMYK JPEGs, TIFFs with compressions ImageJ can't read |

A plugin that isn't installed is simply not used. The plugin is pure Java and needs no further jars.

## Installation

Copy `Thumbnail_Viewer.jar` of the [latest release](https://github.com/Bio7/swtimagej-thumbnails/releases/latest) into
the `plugins` folder of SWTImageJ and restart it, or install it with the Plugin Manager.

## Plugins > Thumbnails > Thumbnail Viewer...

| Button | |
|---|---|
| Open | choose a folder |
| Refresh | list the folder again (new and deleted files) and reload the thumbnails from the cache |
| Sub-folders | also the images of the sub-folders: a header above the images of each folder shows its path and the number of files |
| Small, Medium, Large | thumbnails of 50, 100 or 200 points (sharp on high resolution displays) |
| Images in a row | a fixed number, or *Fit width* |
| Zoom | 25 % to 400 % of the thumbnails |
| Overview | all thumbnails at the right; the blue frame is the visible part. A click or drag scrolls the thumbnails there, the mouse wheel and the arrow keys scroll the overview |
| Open With | the reader of each file type (see below) |

In the thumbnails:

* **Double click:** opens the image. A `.lut` file is applied to the current image.
* **Double click with the right button**, or a double click on a folder header: opens the folder in the file manager.
* **Arrow keys, Page Up/Down, Home, End:** move the selection; **Enter** opens the image.
* **The ⓘ button** of the thumbnail under the mouse (or of the selected one), or **Cmd/Ctrl+I**: opens a window with
  the image information (size, type, the reader). Several windows can stay open, e.g., to compare images.

A file which no reader can read shows an error icon. A folder with more than 5000 images asks whether only the first
5000 are shown.

### Open with

If several readers can read a file (e.g. a TIFF with ImageJ or Bio-Formats), a double click asks which one opens it. The
choice of the last time is selected. **Don't ask again** keeps the choice for the file type. **Open With** in the toolbar
shows and changes these choices (*Ask* shows the dialog again). The thumbnail is created by the chosen reader too.

### Macro

```
run("Thumbnail Viewer...", "folder=/path/to/images");
```

**Plugins > Thumbnails > Clear Thumbnail Cache** removes the cached thumbnails (folder `thumbcache` in the ImageJ
preferences folder, at most 512 MB; the oldest thumbnails are removed first).

### For applications that embed SWTImageJ

**Other readers** (e.g. GDAL for georeferenced images): put reader objects into the list
`System.getProperties().get("ijthumbs.readers")` (a `java.util.List`; create it if it is missing). The plugin calls their
public methods by name: `String name()`, `String description()`, `boolean isAvailable()`, `boolean accepts(File)`,
`ImagePlus thumbnail(File, int)` and `void open(File)` (`description` and `isAvailable` are optional). The application
needs no class of the plugin, and the readers stay registered when the plugins are loaded again (*Refresh Menus*).

**Showing the window in a view:** the shell of the window has the data `"swtimagej.dockable"` (the name for a view,
"Thumbnails") and `"swtimagej.dockable.command"` (the menu command, "Thumbnail Viewer..."). An application can move the
controls of the shell into a view of its own and keep the shell hidden; the plugin then doesn't bring the hidden shell
to front when its command runs again.

## Build

Requires Java 21 and Maven. Copy `org.eclipse.swt.imagej_*.jar` from your SWTImageJ installation (folder `plugins`) to
`lib/org.eclipse.swt.imagej.jar`, or pass its location with `-Dswtimagej.jar=...`. Then:

```
mvn package
```

The jar is `target/Thumbnail_Viewer.jar`. With `-Dswtimagej.plugins=/path/to/SWTImageJ/plugins` it is also copied there.

## License

[Eclipse Public License 2.0](LICENSE). The toolbar icons (`src/main/resources/ijthumbs/icons`) are part of this project
and have the same license.
