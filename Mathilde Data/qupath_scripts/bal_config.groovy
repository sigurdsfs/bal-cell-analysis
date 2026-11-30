/**
 * Every machine-specific path in one place.
 *
 * Scripts load it with:
 *     def CFG = evaluate(new File(scriptDir, "bal_config.groovy"))
 * and fall back to their own defaults if it is missing, so they still run standalone.
 *
 * TO MOVE THIS PROJECT TO ANOTHER COMPUTER: nothing, normally. Every folder below is
 * derived from where THIS FILE sits, and the conda environments are looked for under the
 * account that is running QuPath. install.ps1 still writes a `bal_config.local.groovy`,
 * which is git-ignored and overrides the values below key by key -- use it when something
 * lives somewhere unusual. Run `qupath_check_paths.groovy` to see what was resolved.
 *
 * Paths are checked when used, not here, so a missing optional tool costs nothing.
 */

// --- where am I? ---------------------------------------------------------------
// An evaluated script cannot ask for its own path, so the script that loaded this one puts
// the folder it found it in into BAL_CONFIG_DIR. QuPath's own scripts folder is the fallback,
// made canonical so the junction resolves to the real checkout rather than to the link.
// WHY THIS MATTERS: these paths used to be literals on the development machine. On any other
// computer every one of them pointed at an account that does not exist, and the error named
// a stranger's home folder instead of saying what was actually missing.
def balHere = null
try {
    if (binding.hasVariable("BAL_CONFIG_DIR")) {
        def d = new File(binding.getVariable("BAL_CONFIG_DIR").toString())
        if (new File(d, "bal_config.groovy").exists()) balHere = d.getCanonicalFile()
    }
    if (balHere == null) {
        def sp = qupath.lib.gui.UserDirectoryManager.getInstance().getScriptsDirectoryPath()
        if (sp != null) {
            def d = new File(sp.toString()).getCanonicalFile()
            if (new File(d, "bal_config.groovy").exists()) balHere = d
        }
    }
} catch (Throwable ignored) { }
// qupath_scripts -> "Mathilde Data" -> the checkout itself.
def balRoot = balHere?.getParentFile()?.getParentFile()
def R = (balRoot != null && balRoot.exists()) ? balRoot.getAbsolutePath().replace('\\', '/')
                                              : "C:/Users/Labsfs/Desktop/Mathilde"

// --- the conda environments ----------------------------------------------------
// Looked for under the account running QuPath, then the usual machine-wide installs, then
// the two accounts this was developed on. The first path that EXISTS wins, at the point of
// use, so listing somewhere that is absent costs nothing.
def balHome = System.getProperty("user.home").replace('\\', '/')
def balEnvPaths = { String envName ->
    ["AppData/Local/miniconda3", "AppData/Local/anaconda3", "AppData/Local/miniforge3",
     "miniconda3", "anaconda3", "miniforge3"].collect { "${balHome}/${it}/envs/${envName}/python.exe" } +
            ["C:/ProgramData/miniconda3/envs/${envName}/python.exe",
             "C:/ProgramData/anaconda3/envs/${envName}/python.exe",
             "C:/Users/Labsfs/AppData/Local/miniconda3/envs/${envName}/python.exe",
             "C:/Users/lababr/AppData/Local/anaconda3/envs/${envName}/python.exe"]
}

def cfg = [
    // --- Python environments --------------------------------------------------
    // cellpose 4 (cpsam) + transformers + Phikon-v2: segmentation and all classification.
    pythonCellpose4 : balEnvPaths("cellpose_seg"),
    // cellpose 3 (cyto2/cyto3): a separate env because the two versions cannot coexist.
    pythonCellpose3 : balEnvPaths("cellpose3"),

    // --- Folders ---------------------------------------------------------------
    projectRoot     : R,
    balClassifyDir  : R + "/Mathilde Data/bal_classify",
    groundTruthDir  : R + "/Mathilde Data/cellpose_ground_truth",
    // Full-resolution pixels for the Python side (series 2, level 0 of the OME-Zarr).
    zarrPath        : R + "/SFS/bal2.zarr/2/0",
    instansegDir    : System.getProperty("user.home") + "/QuPath/v0.7/instanseg/downloaded",

    // --- Slide defaults --------------------------------------------------------
    // 40x_BF_01 of Image_BAL_#2.vsi, from its own OME metadata.
    pixelSizeUm     : 0.137,
    // Median cell diameter measured on this slide; cyto2/cyto3 need it, cpsam ignores it.
    cellDiameterPx  : 58,
    // How far outside each region Cellpose may look, so a cell crossing the region edge is
    // segmented whole instead of being clipped to the edge. A cell this script KEEPS has its
    // centroid inside the region, so it reaches at most half its own width outwards --
    // 87 px = 12 um for the largest cell measured here (173 px). 20 um leaves margin.
    // Set 0 to go back to clipping. See bal_regions.groovy for why clipping was the problem.
    regionPadUm     : 20,

    // --- Classifier crops ------------------------------------------------------
    // The window the transformer sees around each cell, in full-resolution pixels.
    // 128 px = 17.5 um: the cell plus a little of its surroundings.
    cropPx          : 128,
    // How that window is cleaned up before embedding. See bal_crops.groovy.
    //   NEIGHBOURS_OUT  paint the OTHER segmented cells out with the local background --
    //                   the default, because a crowded smear otherwise puts a lymphocyte
    //                   in its macrophage neighbour's embedding
    //   CELL_ONLY       paint everything outside the cell (no context at all)
    //   CONTEXT         raw window, neighbours included (what we did before)
    // CHANGING THIS INVALIDATES A SAVED CLASSIFIER. The style is recorded in the manifest
    // and in the saved model, and predicting with a mismatch is refused rather than
    // silently scored on the wrong kind of picture -- re-export and retrain after a change.
    cropStyle       : "NEIGHBOURS_OUT",
]

// A per-machine override file, git-ignored. Only the keys it sets are replaced.
// Beside this file first -- the old code looked under user.home and then at cfg.projectRoot,
// which at that moment was still the literal default, so on a machine whose QuPath user
// directory had moved the override was never found and every path stayed the developer's.
def balDefaults = new LinkedHashMap(cfg)
// The override belongs to THIS checkout, so once we know where this file is, that is the
// only place to look. Falling back to user.home as well let one checkout's override be
// applied to another's paths -- the harness caught exactly that.
def localCandidates = (balHere != null)
        ? [new File(balHere, "bal_config.local.groovy")]
        : [new File(System.getProperty("user.home") + "/QuPath/v0.7/scripts", "bal_config.local.groovy"),
           new File(cfg.projectRoot + "/Mathilde Data/qupath_scripts", "bal_config.local.groovy")]
try {
    def local = localCandidates.find { it.exists() }
    if (local != null) {
        def overrides = evaluate(local)
        if (overrides instanceof Map) {
            cfg.putAll(overrides)
            println "bal_config: applied ${overrides.size()} override(s) from ${local.getAbsolutePath()}"
            // A file copied from another computer, or written before the folder moved, would
            // otherwise override good paths with paths that do not exist. Keep what is there,
            // fall back to the derived value for what is not, and say which.
            ["projectRoot", "balClassifyDir", "groundTruthDir"].each { k ->
                if (overrides.containsKey(k) && !new File(cfg[k].toString()).exists()
                        && new File(balDefaults[k].toString()).exists()) {
                    println "bal_config: ${k} in ${local.getName()} does not exist (${cfg[k]});"
                    println "            using ${balDefaults[k]} instead. Re-run install.cmd to refresh that file."
                    cfg[k] = balDefaults[k]
                }
            }
            // The python keys are LISTS of candidates, so the derived ones are appended
            // rather than replaced: a stale first entry then costs nothing.
            ["pythonCellpose4", "pythonCellpose3"].each { k ->
                if (overrides.containsKey(k)) {
                    def given = cfg[k] instanceof List ? cfg[k] : [cfg[k].toString()]
                    cfg[k] = (given + balDefaults[k]).unique()
                }
            }
        }
    }
} catch (Exception e) {
    // A broken local file must never stop the pipeline; the defaults above still work.
    println "bal_config: ignoring bal_config.local.groovy (${e.getMessage()})"
}

// Convenience: first path in the list that exists, or null.
cfg.firstExisting = { List<String> candidates -> candidates.find { new File(it).exists() } }

cfg
