// The segmentation mask class filter: only the ticked classes reach the mask, the masks
// stay INSTANCE-labelled, and a filtered export can never overwrite the real ground truth.
//
// WHY THAT LAST ONE MATTERS MOST: the patch filename is <tag>_region_N_masks.tif whether the
// mask was filtered or not. If a filtered export wrote into the corpus it would replace the
// full ground truth for that region with one missing most of its cells -- and Cellpose would
// then be taught that those cells are background, which is the exact bug this whole export
// script was written to avoid.
//
// Builds its own image, so it needs no project and no slide.
import static qupath.lib.scripting.QP.*
import java.awt.image.BufferedImage
import qupath.lib.images.ImageData
import qupath.lib.images.servers.WrappedBufferedImageServer
import qupath.lib.regions.ImagePlane
import qupath.lib.roi.ROIs
import qupath.lib.objects.PathObjects

def balSelf = (binding.hasVariable("qupath.script.file") ? binding.getVariable("qupath.script.file") : null) ?:
        System.getProperty("qupath.script.file")
if (balSelf == null)
    throw new IllegalStateException("Run this harness from its file, not pasted into the editor: " +
            "it finds the scripts relative to itself.")
def BAL_SCRIPTS = new File(balSelf.toString()).getCanonicalFile()
        .getParentFile().getParentFile().getAbsolutePath().replace('\\', '/')
def DIR = new File("${BAL_SCRIPTS}")
def PRE = """
import static qupath.lib.scripting.QP.*
import static qupath.lib.gui.scripting.QPEx.*
import qupath.fx.dialogs.Dialogs
import qupath.lib.roi.*
import qupath.lib.objects.*
import qupath.lib.objects.classes.*
import qupath.lib.regions.*
import qupath.lib.measurements.*
"""

def fresh = { String name ->
    def d = new File(System.getProperty("java.io.tmpdir"), name)
    if (d.exists()) d.deleteDir()
    d.mkdirs()
    d
}

int pass = 0, fail = 0
def check = { String what, boolean ok, String detail = "" ->
    if (ok) pass++ else fail++
    println "  ${ok ? 'ok  ' : 'FAIL'} ${what}${!ok && detail ? '  -- got: ' + detail : ''}"
}

// --- a synthetic image with cells of three kinds -----------------------------
def server = new WrappedBufferedImageServer("classfilter-test",
        new BufferedImage(400, 400, BufferedImage.TYPE_INT_RGB))
def imageData = new ImageData<BufferedImage>(server)
setBatchProjectAndImage(null, imageData)
if (getCurrentHierarchy() == null) { println "FAIL  the synthetic image did not take"; return }
def PLANE = ImagePlane.getDefaultPlane()

removeAllObjects()
def region = PathObjects.createAnnotationObject(ROIs.createRectangleROI(10, 10, 380, 380, PLANE),
        getPathClass("Validation"))
addObject(region)
// Two of each: two macrophages, two lymphocytes, two with no class at all. Well apart, so
// every one of them survives as its own label however the mask is written.
def made = [:]
[["Macrophage", 30], ["Macrophage", 90], ["Lymphocyte", 150], ["Lymphocyte", 210],
 [null, 270], [null, 330]].each { cls, y ->
    def a = PathObjects.createAnnotationObject(ROIs.createRectangleROI(40, y, 30, 30, PLANE),
            cls == null ? null : getPathClass(cls))
    addObject(a)
    made[cls ?: "(unclassified)"] = (made[cls ?: "(unclassified)"] ?: 0) + 1
}
fireHierarchyUpdate()
println "SETUP: ${made.collect { k, v -> "${v} ${k}" }.join(', ')} inside a Validation rectangle"

// Always a Set, even when there is no file: a sentinel number here turns a missing mask
// into "No signature of method: size" twenty lines later instead of a failed check.
def countLabels = { File f ->
    def set = new HashSet<Integer>()
    if (f == null || !f.exists()) return set
    def im = javax.imageio.ImageIO.read(f)
    if (im == null) return set
    def ra = im.getRaster()
    for (int y = 0; y < im.getHeight(); y++)
        for (int x = 0; x < im.getWidth(); x++) { int v = ra.getSample(x, y, 0); if (v > 0) set << v }
    set
}
def maskIn = { File dir ->
    dir.exists() ? ((dir.list() ?: []).find { it.endsWith("_masks.tif") }?.with { new File(dir, it) }) : null
}

// Pixel size 1.0 so the export writes the region at its own scale: the default 0.137 against
// an uncalibrated image would upsample it 7x for no benefit.
BAL_PIXEL_SIZE_UM = 1.0d
BAL_EXPORT_CROPS = false
BAL_EXPORT_SEG = true
BAL_EXPORT_TARGET = 'SOMA'

// --- 1. no filter: every cell, in the corpus itself --------------------------
println ""
println "=== no filter (the default) ==="
def TMP = fresh("bal_classfilter")
BAL_GT_DIR = TMP.getAbsolutePath()
BAL_SEG_CLASSES = ""
evaluate(PRE + new File(DIR, "qupath_export_labels.groovy").text)

def plainMask = maskIn(new File(TMP, "test"))
def plainLabels = countLabels(plainMask)
check("mask written straight into the corpus, not a subfolder", plainMask != null)
check("all 6 cells are in the mask", plainLabels.size() == 6, "${plainLabels.size()}")
check("no by_class folder was created", !new File(TMP, "by_class").exists())
long plainStamp = plainMask?.lastModified() ?: 0
long plainSize = plainMask?.length() ?: 0

// --- 2. one class ------------------------------------------------------------
println ""
println "=== filter: Macrophage ==="
BAL_SEG_CLASSES = "Macrophage"
evaluate(PRE + new File(DIR, "qupath_export_labels.groovy").text)

def byClass = new File(TMP, "by_class")
def filtMask = maskIn(new File(byClass, "test"))
def filtLabels = countLabels(filtMask)
check("filtered mask went to by_class/", filtMask != null && filtMask.exists())
check("only the 2 macrophages are in it", filtLabels.size() == 2, "${filtLabels.size()}")
check("they are still INSTANCE labels, not one merged blob",
        filtLabels.size() == 2 && filtLabels.max() >= 2, "labels ${filtLabels.sort()}")
check("the unfiltered ground truth was NOT overwritten",
        plainMask.length() == plainSize && plainMask.lastModified() == plainStamp,
        "size ${plainMask.length()} vs ${plainSize}")
check("the unfiltered mask still holds all 6", countLabels(plainMask).size() == 6)

// --- 3. a class plus the unclassified cells ----------------------------------
println ""
println "=== filter: Macrophage + (unclassified) ==="
BAL_SEG_CLASSES = "Macrophage;(unclassified)"
evaluate(PRE + new File(DIR, "qupath_export_labels.groovy").text)
check("2 macrophages + 2 unclassified = 4 in the mask",
        countLabels(maskIn(new File(byClass, "test"))).size() == 4,
        "${countLabels(maskIn(new File(byClass, 'test'))).size()}")

// --- 4. two cell types --------------------------------------------------------
println ""
println "=== filter: Macrophage + Lymphocyte ==="
BAL_SEG_CLASSES = "Macrophage;Lymphocyte"
evaluate(PRE + new File(DIR, "qupath_export_labels.groovy").text)
check("the 4 classified cells are in, the 2 unclassified are out",
        countLabels(maskIn(new File(byClass, "test"))).size() == 4,
        "${countLabels(maskIn(new File(byClass, 'test'))).size()}")

// --- 5. a class nothing in the image carries ----------------------------------
println ""
println "=== filter: Eosinophil (nothing here carries it) ==="
BAL_SEG_CLASSES = "Eosinophil"
evaluate(PRE + new File(DIR, "qupath_export_labels.groovy").text)
check("the mask is empty rather than full", countLabels(maskIn(new File(byClass, "test"))).size() == 0,
        "${countLabels(maskIn(new File(byClass, 'test'))).size()}")

// --- 6. a comma-separated list is accepted too ---------------------------------
println ""
println "=== filter given with commas ==="
BAL_SEG_CLASSES = "Macrophage, Lymphocyte"
evaluate(PRE + new File(DIR, "qupath_export_labels.groovy").text)
check("'Macrophage, Lymphocyte' means the same as the semicolon form",
        countLabels(maskIn(new File(byClass, "test"))).size() == 4,
        "${countLabels(maskIn(new File(byClass, 'test'))).size()}")

TMP.deleteDir()
resetBatchProjectAndImage()
println ""
println "${pass} checks passed, ${fail} failed"
if (fail > 0) throw new IllegalStateException("${fail} check(s) failed")
