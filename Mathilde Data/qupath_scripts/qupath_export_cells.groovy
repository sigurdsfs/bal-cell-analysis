/**
 * Exports segmented cells to GeoJSON for the classifier, and imports the predictions back.
 *
 * EXPORT (default): writes every cell -- outline, nucleus outline, measurements and any
 * class you have set by hand -- to bal_classify/cells.geojson. The Python side reads that,
 * embeds each cell with a pathology foundation model and predicts a type.
 *
 * It also cuts ONE CROP PER CELL from the open image (BAL_EXPORT_CROPS, on by default) and
 * writes cells_manifest.csv next to them. WHY: the transformer needs pixels, and the only
 * other way to get them was a hard-coded zarr of a single slide -- on any other image the
 * coordinates were clamped into that zarr's bounds and you silently embedded unrelated
 * tissue. Crops from QuPath work on every slide and need nothing converted first.
 *
 * The crops match qupath_export_labels.groovy exactly -- same size, same downsample 1.0,
 * centred on the centroid -- because a classifier trained on its crops is applied to
 * these, and a different framing would shift every embedding.
 *
 * IMPORT: set MODE = 'IMPORT' to read bal_classify/predictions.csv back in and apply the
 * predicted class to each cell, so you can view, correct and retrain from inside QuPath.
 * The CSV needs an 'id' column matching the exported ids, plus 'prediction' and optionally
 * 'probability'.
 *
 * Hand-labelled cells are what the classifier trains on, so label some first:
 * select a cell, right-click > Set class (or use the Annotations tab's class list).
 */

import qupath.lib.objects.PathObject
import qupath.lib.io.PathIO
import qupath.lib.images.writers.ImageWriterTools
import qupath.lib.regions.RegionRequest
import qupath.lib.roi.ROIs

// Machine-specific paths come from bal_config.groovy (with bal_config.local.groovy
// overriding it); the literals below are only a fallback for running this file alone.
def CFG = [:]
def balScriptDir = null
try {
    // WHERE bal_config.groovy lives is resolved, never assumed. This file may be running
    // from the repository, from the junction QuPath calls "scripts", or be evaluated by the
    // dialog -- and on someone else's computer none of those is where it sits here. The old
    // code guessed user.home + "/QuPath/v0.7/scripts" and then a literal path on the
    // development machine, so on a computer whose QuPath user directory had been moved,
    // every path silently reverted to an account that does not exist there.
    def dirs = []
    def here = (binding.hasVariable("qupath.script.file") ? binding.getVariable("qupath.script.file") : null) ?:
            System.getProperty("qupath.script.file")
    if (here) dirs << new File(here.toString()).getParentFile()
    try {
        // QuPath's OWN scripts folder, wherever the user has put it.
        def sp = qupath.lib.gui.UserDirectoryManager.getInstance().getScriptsDirectoryPath()
        if (sp != null) dirs << new File(sp.toString())
    } catch (Throwable ignored) { }
    dirs << new File(System.getProperty("user.home") + "/QuPath/v0.7/scripts")
    def cfgFile = dirs.findResult { d ->
        (d != null && new File(d, "bal_config.groovy").exists()) ? new File(d, "bal_config.groovy") : null
    }
    if (cfgFile != null) {
        balScriptDir = cfgFile.getParentFile()
        // bal_config.groovy cannot ask where it is; this is how it finds out.
        BAL_CONFIG_DIR = balScriptDir.getCanonicalPath()
        CFG = evaluate(cfgFile) ?: [:]
    }
} catch (Exception ignored) { }


def MODE = binding.hasVariable('BAL_EXPORT_MODE') ? BAL_EXPORT_MODE.toString().toUpperCase() : 'EXPORT'
// Without bal_config, fall back to the folder two levels above the scripts, which is the
// checkout itself wherever it happens to live. A literal path here was the developer's.
def balRepoDir = { String rel ->
    def d = balScriptDir?.getCanonicalFile()?.getParentFile()?.getParentFile()
    (d != null ? new File(d, rel) : new File(rel)).getAbsolutePath().replace('\\', '/')
}
// Where cells.geojson, cells_manifest.csv and predictions.csv live -- the folder the Python
// side runs in. NOT the same knob as BAL_CLASSIFY_DIR, which points at the crops corpus and
// can be moved independently: pointing this at the crops folder would leave the classifier
// reading a parquet from one place and writing predictions to another.
// Overridable so a harness can exercise the import without touching the real folder.
def DIR = new File(binding.hasVariable('BAL_CELLS_DIR') && BAL_CELLS_DIR?.toString()?.trim()
        ? BAL_CELLS_DIR.toString().trim()
        : (CFG.balClassifyDir ?: balRepoDir("Mathilde Data/bal_classify")))
DIR.mkdirs()
boolean WITH_CROPS = binding.hasVariable('BAL_EXPORT_CROPS') ? BAL_EXPORT_CROPS as boolean : true
// Must stay equal to qupath_export_labels.groovy's crop: the classifier is trained on
// those and applied to these.
int CROP = binding.hasVariable('BAL_CROP_PX') ? BAL_CROP_PX as int : (CFG.cropPx ?: 128)
def CROP_STYLE = binding.hasVariable('BAL_CROP_STYLE') ? BAL_CROP_STYLE.toString()
        : (CFG.cropStyle ?: 'NEIGHBOURS_OUT')

def scriptDir = null
def scriptPath = (binding.hasVariable("qupath.script.file") ? binding.getVariable("qupath.script.file") : null) ?:
        System.getProperty("qupath.script.file")
if (scriptPath) scriptDir = new File(scriptPath.toString()).getParentFile()
if (scriptDir == null || !new File(scriptDir, "bal_crops.groovy").exists())
    scriptDir = new File(System.getProperty("user.home"), "QuPath/v0.7/scripts")

def cells = getCellObjects()
if (cells.isEmpty()) cells = getDetectionObjects()
if (cells.isEmpty()) {
    Dialogs.showErrorMessage("Export cells", "No cells found. Run the segmentation first.")
    return
}

if (MODE == 'EXPORT') {
    def file = new File(DIR, "cells.geojson")
    exportObjectsToGeoJson(cells, file.getAbsolutePath(), "FEATURE_COLLECTION")
    int labelled = cells.count { it.getPathClass() != null }
    println "Exported ${cells.size()} cells to ${file}"
    // WHAT those labels are for depends entirely on the mode, and saying "training set"
    // in every mode was actively misleading: in PREDICT nothing is fitted at all, and the
    // message read as though the saved model were being retrained on this slide's labels.
    def classifyMode = binding.hasVariable('BAL_CLASSIFY_MODE') ?
            BAL_CLASSIFY_MODE.toString().toUpperCase() : null
    if (classifyMode == 'PREDICT') {
        println "  ${labelled} already carry a class. NOTHING IS TRAINED in predict mode: the"
        println "  saved classifier is applied as it is, and these cells keep the class you set"
        println "  (they are skipped entirely unless 'also re-predict' is ticked)."
    } else if (classifyMode == 'EXPLORE') {
        println "  ${labelled} already carry a class (explore only clusters; labels are not used)"
    } else {
        println "  ${labelled} already carry a class (these become the training set)"
        if (labelled < 40)
            println "  TIP: label ~40-60 cells per type before training -- right-click a cell > Set class"
    }

    if (!WITH_CROPS) return

    // --- one crop per cell, cut from THIS image ------------------------------
    def server = getCurrentImageData().getServer()
    def imageName = qupath.lib.common.GeneralTools
            .stripExtension(server.getMetadata().getName()).replaceAll(/[^A-Za-z0-9._#-]/, "_")
    // How the crop is made lives in bal_crops.groovy, shared with qupath_export_labels.groovy:
    // the crops a classifier is trained on and the crops it is applied to must be identical.
    def cropsLib = evaluate(new File(scriptDir, "bal_crops.groovy"))
    def cropper = cropsLib.newCropper(server, cells, CROP, CROP_STYLE)
    def cropDir = new File(DIR, "cells_crops")
    // Wipe it first. Crops left behind by the previous image would be embedded along with
    // these and classified as if they came from this slide.
    int stale = 0
    if (cropDir.exists()) cropDir.listFiles()?.each { if (it.delete()) stale++ }
    cropDir.mkdirs()
    if (stale > 0) println "  (cleared ${stale} crop(s) from a previous run)"

    // Every measurement any cell carries, so the explore montage can still report medians.
    def measNames = []
    cells.each { c -> c.getMeasurementList().getNames().each { if (!(it in measNames)) measNames << it } }

    def csvCell = { v -> '"' + v.toString().replace('"', '""') + '"' }
    def rows = []
    int written = 0, failed = 0, totalPainted = 0, withNeighbours = 0
    cells.each { cell ->
        def roi = cell.getROI()
        double cx = roi.getCentroidX(), cy = roi.getCentroidY()
        def name = "${cell.getID().toString()}.png"
        try {
            def r = cropper.write(cell, new File(cropDir, name))
            written++
            totalPainted += r.painted
            if (r.painted > 0) withNeighbours++
            def cls = cell.getPathClass()?.toString() ?: ""
            def ml = cell.getMeasurementList()
            rows << ([csvCell(cell.getID().toString()), csvCell("cells_crops/" + name), csvCell(cls),
                      csvCell(imageName), csvCell(CROP_STYLE), Math.round(cx), Math.round(cy)] +
                     measNames.collect { ml.containsKey(it) ? ml.get(it) : "" }).join(",")
        } catch (Exception e) {
            failed++
            if (failed <= 3) println "  (no crop for the cell at ${(int) cx},${(int) cy}: ${e.getMessage()})"
        }
    }
    def manifest = new File(DIR, "cells_manifest.csv")
    manifest.text = (["id", "crop", "qupath_class", "image", "crop_style", "x", "y"].collect { csvCell(it) } +
                     measNames.collect { csvCell(it) }).join(",") + "\n" + rows.join("\n") + "\n"
    println "  ${written} crop(s) of ${CROP} px written to ${cropDir.getName()}/, indexed in ${manifest.getName()}"
    println "  crop style: ${CROP_STYLE}" + (CROP_STYLE == 'NEIGHBOURS_OUT'
            ? " -- ${totalPainted} neighbouring cell(s) painted out across ${withNeighbours} of ${written} crops"
            : "")
    if (CROP_STYLE == 'CONTEXT')
        println "  WARNING: neighbouring cells are left in the crop, so a crowded cell is" +
                " embedded together with whatever is beside it"
    if (failed > 0)
        println "  WARNING: ${failed} cell(s) got no crop and are NOT in the manifest, so they" +
                " will not be classified"
    return
}

// --- IMPORT -----------------------------------------------------------------
def csv = new File(DIR, "predictions.csv")
if (!csv.exists()) {
    Dialogs.showErrorMessage("Import predictions", "Not found:\n${csv}\n\nRun the Python classifier first.")
    return
}
def lines = csv.readLines()
if (lines.size() < 2) {
    Dialogs.showErrorMessage("Import predictions", "predictions.csv has no rows.")
    return
}
def header = lines[0].split(",").collect { it.trim().replaceAll('^"|"$', '') }
int idCol = header.indexOf("id"), predCol = header.indexOf("prediction"), probCol = header.indexOf("probability")
// The class actually to be SET, which is not always the most likely one: classify_cells.py
// puts 'Uncertain' here when the top probability is under the confidence floor. Older files
// have no such column, and then the most likely class is what goes on -- as before.
int appliedCol = header.indexOf("applied")
// Top probability minus runner-up. Tells "nothing fits" (both low) apart from "two classes
// fit equally" (both high, close together), which the probability alone cannot.
int marginCol = header.indexOf("margin")
if (idCol < 0 || predCol < 0) {
    Dialogs.showErrorMessage("Import predictions", "predictions.csv needs 'id' and 'prediction' columns.")
    return
}

def byId = [:]
cells.each { byId[it.getID().toString()] = it }

int applied = 0, missed = 0, uncertain = 0
def appliedCounts = [:].withDefault { 0 }
lines.drop(1).each { line ->
    def parts = line.split(",").collect { it.trim().replaceAll('^"|"$', '') }
    if (parts.size() <= Math.max(idCol, predCol)) return
    def cell = byId[parts[idCol]]
    if (cell == null) { missed++; return }
    // 'applied' when the file has it, the argmax otherwise: a file written before the
    // confidence floor existed still imports exactly as it used to.
    def cls = (appliedCol >= 0 && parts.size() > appliedCol && parts[appliedCol]) ?
            parts[appliedCol] : parts[predCol]
    cell.setPathClass(getPathClass(cls))
    appliedCounts[cls]++
    if (cls == "Uncertain") uncertain++
    try {
        def ml = cell.getMeasurementList()
        // Clear first. A cell re-predicted from a file that no longer carries a column
        // would otherwise keep the previous run's number, and a stale 0.97 beside a fresh
        // class is worse than no number at all.
        ["prediction_probability", "prediction_margin"].each { ml.remove(it) }
        if (probCol >= 0 && parts.size() > probCol) ml.put("prediction_probability", parts[probCol] as double)
        if (marginCol >= 0 && parts.size() > marginCol) ml.put("prediction_margin", parts[marginCol] as double)
        ml.close()
    } catch (ignored) { }
    applied++
}
fireHierarchyUpdate()
println "Applied ${applied} predictions" + (missed > 0 ? ", ${missed} ids not found in this image" : "")
appliedCounts.sort { -it.value }.each { cls, n -> println "  ${n}  ${cls}" }
if (uncertain > 0) {
    println ""
    println "${uncertain} cell(s) came back as 'Uncertain': the classifier's best guess was below"
    println "  the confidence floor, so no cell type was put on them. predictions.csv keeps the"
    println "  class each WOULD have had, with its probability. These are the ones worth"
    println "  labelling by hand -- they are where the model is weakest."
}
println "Every cell carries prediction_probability" + (marginCol >= 0 ? " and prediction_margin" : "") +
        " as a measurement."
println "  Measure > Show detection measurements to sort by it, or Measure > Show measurement"
println "  maps to colour the cells by how confident the call was."
println "Cells are now classified -- correct any mistakes by hand, then re-export and retrain."
