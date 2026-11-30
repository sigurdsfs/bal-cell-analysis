/**
 * RETIRED -- nothing in the dialog reaches this script any more. Use
 * qupath_export_labels.groovy ("Export labelled cells"), which does both halves of the
 * export with a tick box each.
 *
 * WHY IT WAS RETIRED: it drives the extension's own exporter, which builds its mask with
 * useFilter(o -> o.getPathClass() == null), so every cell you classify "Macrophage" is
 * dropped from the mask while its pixels stay in the image -- taught to Cellpose as
 * background. That made labelling a cell for the classifier and using it for segmentation
 * mutually exclusive, which is the whole problem qupath_export_labels.groovy solves.
 *
 * It is kept on disk, and still runs standalone, for the ONE thing it does that the
 * replacement does not: it walks every image in the project in a single run, whereas the
 * replacement does the open image (use qupath_batch_slides.groovy for a whole project).
 * Only safe when no cell carries a cell-type class.
 *
 * ---
 *
 * Exports this project's corrected ground truth into a shared corpus folder, so training
 * data accumulates across slides and projects instead of living inside one project.
 *
 * WHY THIS EXISTS
 * The extension normally exports patches and trains in one go, wiping the export folder
 * first (Cellpose2D line ~998: saveTrainingImages() only runs when cleanTrainingDir is set,
 * and it calls cleanDirectory() immediately before). That is fine for a single project,
 * but it would delete a corpus you had built up over weeks.
 *
 * So the corpus workflow separates the two steps:
 *   1. THIS script exports the current project's Training/Validation rectangles into the
 *      corpus folder, adding to what is already there (never cleaning).
 *   2. qupath_train_cellpose.groovy trains FROM the corpus with cleaning switched off.
 *
 * Patches are named "<imageName>_region_<n>.tif" plus "..._masks.tif", so different slides
 * don't collide and re-exporting the same slide overwrites its own patches rather than
 * duplicating them.
 *
 * TWO THINGS TO WATCH with a shared corpus, both from that naming:
 *   - Images with the SAME NAME in different projects overwrite each other. Give slides
 *     distinct names, or keep one corpus per study.
 *   - The index <n> is positional. Delete a rectangle and re-export, and the leftover
 *     higher-numbered patch stays behind as orphaned ground truth. Clear that slide's
 *     files by hand if you remove regions.
 *
 * NOTE: the export covers EVERY image in the current project that has Training/Validation
 * rectangles, so you only need to run it once per project, not once per image.
 *
 * Save the project first -- the export reads saved data, not the screen. (This script saves
 * the current image for you; other images in the project must already be saved.)
 *
 * MUST BE RUN FROM THE QUPATH WINDOW: saveTrainingImages() calls QPEx.getQuPath().getProject()
 * internally, which is null on the command line. Same limitation as training itself.
 */

import qupath.ext.biop.cellpose.Cellpose2D
import qupath.ext.biop.cellpose.CellposeSetup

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


// Without bal_config, fall back to the folder two levels above the scripts, which is the
// checkout itself wherever it happens to live. A literal path here was the developer's.
def balRepoDir = { String rel ->
    def d = balScriptDir?.getCanonicalFile()?.getParentFile()?.getParentFile()
    (d != null ? new File(d, rel) : new File(rel)).getAbsolutePath().replace('\\', '/')
}
def CORPUS = binding.hasVariable('BAL_GT_DIR') ? new File(BAL_GT_DIR.toString())
        : new File(CFG.groundTruthDir ?: balRepoDir("Mathilde Data/cellpose_ground_truth"))
def MODEL = binding.hasVariable('BAL_MODEL') ? BAL_MODEL.toString() : 'cyto3'
double DIAM = binding.hasVariable('BAL_DIAMETER') ? BAL_DIAMETER as double : 58

// Same environment wiring as the other scripts.
def balCondaPython = { String envName ->
    // No bal_config: look for the environment under this account's usual conda homes. The
    // old fallback named two specific Windows accounts, so it found nothing anywhere else.
    def home = System.getProperty("user.home").replace('\\', '/')
    ["AppData/Local/miniconda3", "AppData/Local/anaconda3", "AppData/Local/miniforge3",
     "miniconda3", "anaconda3", "miniforge3"].collect { "${home}/${it}/envs/${envName}/python.exe" } +
            ["C:/ProgramData/miniconda3/envs/${envName}/python.exe",
             "C:/ProgramData/anaconda3/envs/${envName}/python.exe"]
}
def samPython = (CFG.pythonCellpose4 ?: balCondaPython('cellpose_seg')).find { new File(it).exists() }
def legacyPython = (CFG.pythonCellpose3 ?: balCondaPython('cellpose3')).find { new File(it).exists() }
if (samPython != null) CellposeSetup.getInstance().setCellposeSAMPythonPath(samPython)
if (legacyPython != null) CellposeSetup.getInstance().setCellposePythonPath(legacyPython)

// Save first: the export reads each image's saved data from the project.
def entry = getProjectEntry()
if (entry != null) {
    try {
        entry.saveImageData(getCurrentImageData())
    } catch (Exception e) {
        println "WARNING: couldn't save this image's data (${e.getMessage()}) -- unsaved corrections won't be exported"
    }
}

// With 39 slides in play, two projects can hold images with the same name, and the
// extension names patches "<imageName>_region_<n>" -- so they would overwrite each other in
// a shared corpus. Prefixing with the project name keeps every slide's ground truth separate.
def PREFIX = binding.hasVariable('BAL_GT_PREFIX') ? BAL_GT_PREFIX.toString().trim() :
        (getProject() != null ? qupath.lib.projects.Projects.getBaseDirectory(getProject())?.getName() : "")
def safePrefix = PREFIX ? PREFIX.replaceAll(/[^A-Za-z0-9._-]/, "_") : ""

def before = countPairs(CORPUS)

def builder = Cellpose2D.builder(MODEL)
        .pixelSize(0.137)
        .groundTruthDirectory(CORPUS)      // where the patches land
// deliberately NO .cleanTrainingDir() -- that would erase the corpus
if (MODEL == 'cpsam' || (binding.hasVariable('BAL_MODEL_IS_SAM') && BAL_MODEL_IS_SAM))
    builder.useCellposeSAM()
else if (DIAM > 0)
    builder.diameter(DIAM)

def cellpose = builder.build()
println "Exporting ground truth to ${CORPUS}"
cellpose.saveTrainingImages()

// Tag this run's patches with the project name, so slides from different projects can never
// overwrite one another. Deterministic: re-exporting the same project replaces its own files.
if (safePrefix) {
    int renamed = 0
    ["train", "test"].each { sub ->
        def d = new File(CORPUS, sub)
        (d.listFiles() ?: []).each { f ->
            if (f.isFile() && f.name.endsWith(".tif") && !f.name.startsWith(safePrefix + "__")) {
                def target = new File(d, safePrefix + "__" + f.name)
                if (target.exists()) target.delete()
                if (f.renameTo(target)) renamed++
            }
        }
    }
    if (renamed > 0) println "Tagged ${renamed} file(s) with the project prefix '${safePrefix}__'"
}

def after = countPairs(CORPUS)

// Per-slide coverage: with many slides it matters which ones are actually represented.
["train", "test"].each { sub ->
    def d = new File(CORPUS, sub)
    def bySlide = (d.listFiles() ?: []).findAll { it.name.endsWith("_masks.tif") }
            .groupBy { it.name.replaceAll(/_region_\d+_masks\.tif$/, "") }
    if (!bySlide.isEmpty()) {
        println ""
        println "${sub} patches by slide:"
        bySlide.sort { it.key }.each { slide, files -> println "  ${files.size()}  ${slide}" }
    }
}

println ""
println "=== corpus now holds ==="
println "  train: ${after.train} image/mask pairs (was ${before.train})"
println "  test : ${after.test} image/mask pairs (was ${before.test})"
if (after.train == before.train && after.test == before.test)
    println "  NOTHING WAS ADDED -- did you save the project, and do the rectangles hold corrected outlines?"
println ""
println "Train on the whole corpus with qupath_train_cellpose.groovy, setting the same folder"
println "as the ground truth directory (the GUI's 'Training data folder' field)."

// Counts image/mask pairs, so the numbers mean patches rather than files.
def countPairs(File corpus) {
    def count = { File dir ->
        if (!dir.exists()) return 0
        dir.listFiles()?.count { it.name.toLowerCase().endsWith("_masks.tif") } ?: 0
    }
    [train: count(new File(corpus, "train")), test: count(new File(corpus, "test"))]
}
