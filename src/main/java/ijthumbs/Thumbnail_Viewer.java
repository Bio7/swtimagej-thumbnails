// SPDX-License-Identifier: EPL-2.0
package ijthumbs;

import ij.Macro;
import ij.plugin.PlugIn;

/**
 * Plugins &gt; Thumbnails &gt; Thumbnail Viewer: the thumbnails of the images of a folder.
 * Macro: run("Thumbnail Viewer...", "folder=/path/to/images");
 */
public class Thumbnail_Viewer implements PlugIn {

	@Override
	public void run(String arg) {
		if ("clear".equals(arg)) {
			ThumbnailCache.clear();
			ij.IJ.showStatus("The thumbnail cache has been cleared");
			return;
		}
		String folder = arg == null || arg.isEmpty() ? null : arg;
		String options = Macro.getOptions();
		if (options != null) {
			folder = Macro.getValue(options, "folder", folder);
		}
		ThumbnailViewer.open(folder);
	}
}
