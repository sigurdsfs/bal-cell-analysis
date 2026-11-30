/**
 * "It says something about a folder that isn't mine" -- run this first.
 *
 * Prints every path the pipeline resolves on THIS computer, says which of them exist, and
 * ends with the one thing to do next. Nothing is changed and no project is needed, so it is
 * safe to run at any time:
 *
 *     Automate > User scripts > qupath_check_paths
 *     "QuPath-0.7.0 (console).exe" script qupath_check_paths.groovy
 *
 * WHY THIS EXISTS: the paths used to be literals on the development machine, and a fresh
 * install that missed one of them failed with a message naming a Windows account that did
 * not exist on the computer in front of you. Everything is now derived from where these
 * scripts actually sit -- this script shows what that came to.
 */

def OK = "  [ok]      "
def NO = "  [MISSING] "
def todo = []

println ""
println "=============================================================="
println " BAL path check"
println "=============================================================="

// --- this computer ------------------------------------------------------------
println ""
println "THIS COMPUTER"
println "  Windows account   : " + System.getProperty("user.name")
println "  user.home         : " + System.getProperty("user.home")
def udm = null
try {
    udm = qupath.lib.gui.UserDirectoryManager.getInstance()
    println "  QuPath user dir   : " + udm.getUserPath()
} catch (Throwable t) {
    println "  QuPath user dir   : could not ask QuPath (${t.getClass().getSimpleName()})"
}

// --- where the scripts are ----------------------------------------------------
// Same resolution order the workers use, so what this prints is what they will get.
println ""
println "THE SCRIPTS"
def here = (binding.hasVariable("qupath.script.file") ? binding.getVariable("qupath.script.file") : null) ?:
        System.getProperty("qupath.script.file")
println "  this script       : " + (here ?: "unknown (not run from a file?)")

def dirs = []
if (here) dirs << new File(here.toString()).getParentFile()
try {
    def sp = udm?.getScriptsDirectoryPath()
    if (sp != null) dirs << new File(sp.toString())
} catch (Throwable ignored) { }
dirs << new File(System.getProperty("user.home") + "/QuPath/v0.7/scripts")
// QuPath's scripts folder is usually also the last guess, so the same path appears twice.
dirs = dirs.findAll { it != null }.unique { it.getAbsolutePath() }

dirs.eachWithIndex { d, i ->
    if (d == null) return
    def has = new File(d, "bal_config.groovy").exists()
    println "  candidate ${i + 1}       : ${d}"
    println (has ? "${OK}holds bal_config.groovy" : "${NO}no bal_config.groovy here")
    if (has) {
        def canon = d.getCanonicalPath()
        if (canon != d.getAbsolutePath()) println "             (a link to ${canon})"
    }
}
def cfgFile = dirs.findResult { d ->
    (d != null && new File(d, "bal_config.groovy").exists()) ? new File(d, "bal_config.groovy") : null
}
if (cfgFile == null) {
    println ""
    println "  bal_config.groovy was not found in any of those places."
    println "  The scripts will fall back to their own defaults, which is usually not what you want."
    todo << "Run install.cmd, which links this folder into QuPath as its scripts folder."
}

def balScriptDir = cfgFile?.getParentFile()
if (balScriptDir != null) {
    println ""
    println "  using             : " + cfgFile.getCanonicalPath()
    def local = new File(balScriptDir, "bal_config.local.groovy")
    println (local.exists()
            ? "${OK}bal_config.local.groovy is present and will override it"
            : "  [none]    no bal_config.local.groovy -- the derived defaults are used")
    // The siblings the dialog evaluates. A missing one is why a task "does nothing".
    def siblings = ["qupath_bal_gui.groovy", "qupath_cellpose_detection.groovy",
                    "qupath_cells_with_nuclei.groovy", "qupath_cell_features.groovy",
                    "qupath_classify_cells.groovy", "qupath_convert_objects.groovy",
                    "qupath_export_labels.groovy", "qupath_prepare_training.groovy",
                    "qupath_train_cellpose.groovy", "bal_regions.groovy", "bal_crops.groovy"]
    def missing = siblings.findAll { !new File(balScriptDir, it).exists() }
    println (missing.isEmpty()
            ? "${OK}all ${siblings.size()} scripts the dialog needs are beside it"
            : "${NO}missing beside it: ${missing.join(', ')}")
    if (!missing) { } else todo << "Some scripts are missing from ${balScriptDir} -- re-clone or re-copy the folder."
}

// --- what bal_config resolves to ----------------------------------------------
def CFG = [:]
if (cfgFile != null) {
    try {
        BAL_CONFIG_DIR = balScriptDir.getCanonicalPath()
        CFG = evaluate(cfgFile) ?: [:]
    } catch (Exception e) {
        println ""
        println "  bal_config.groovy could not be read: ${e.getMessage()}"
        todo << "bal_config.groovy is broken: ${e.getMessage()}"
    }
}

println ""
println "RESOLVED FOLDERS"
if (CFG.isEmpty()) {
    println "  (no bal_config, so nothing to show -- each script will use its own fallback)"
} else {
    // groundTruthDir and the zarr are created or supplied later, so neither is a failure.
    [["projectRoot", "the checkout itself", true],
     ["balClassifyDir", "the classifier's code and corpus", true],
     ["groundTruthDir", "Cellpose ground truth (created on first export)", false],
     ["zarrPath", "full-resolution pixels for Python (optional)", false]].each { key, what, required ->
        def v = CFG[key]?.toString()
        if (v == null) { println "${NO}${key}: not set" ; return }
        boolean exists = new File(v).exists()
        println (exists ? "${OK}${key}: ${v}" : "  [absent]  ${key}: ${v}")
        println "             ${what}"
        if (!exists && required)
            todo << "${key} does not exist: ${v}"
    }
}

// --- the python environments --------------------------------------------------
println ""
println "PYTHON ENVIRONMENTS"
def balHome = System.getProperty("user.home").replace('\\', '/')
def balEnvPaths = { String envName ->
    ["AppData/Local/miniconda3", "AppData/Local/anaconda3", "AppData/Local/miniforge3",
     "miniconda3", "anaconda3", "miniforge3"].collect { "${balHome}/${it}/envs/${envName}/python.exe" }
}

/** cellpose and torch as that interpreter sees them -- the only answer that counts. */
def describe = { String exe ->
    try {
        def pb = new ProcessBuilder([exe, "-c",
                "import importlib.metadata as m, torch; " +
                "print('cellpose', m.version('cellpose'), '| torch', torch.__version__, " +
                "'| CUDA available:', torch.cuda.is_available())"])
        pb.redirectErrorStream(true)
        def proc = pb.start()
        def out = new StringBuilder()
        proc.getInputStream().eachLine { out.append(it).append(" ") }
        proc.waitFor()
        return out.toString().trim()
    } catch (Exception e) {
        return "could not run it: ${e.getMessage()}"
    }
}

[["cellpose_seg", "pythonCellpose4", "cpsam, the transformer, and all classification"],
 ["cellpose3", "pythonCellpose3", "cyto2 / cyto3 / nuclei"]].each { envName, key, what ->
    def candidates = (CFG[key] ?: balEnvPaths(envName)) as List
    def found = candidates.find { new File(it.toString()).exists() }
    println ""
    println "  ${envName}  -- ${what}"
    if (found == null) {
        println "${NO}not found. Looked for:"
        candidates.each { println "               ${it}" }
        todo << "No ${envName} environment. Run install.cmd, or add its python.exe to bal_config.local.groovy (${key})."
    } else {
        println "${OK}${found}"
        println "             " + describe(found.toString())
    }
}

// --- the extension and the weights --------------------------------------------
println ""
println "CELLPOSE EXTENSION"
try {
    Class.forName("qupath.ext.biop.cellpose.Cellpose2D")
    println "${OK}loaded (qupath.ext.biop.cellpose.Cellpose2D is available)"
} catch (Throwable t) {
    println "${NO}not loaded. Segmentation cannot run."
    todo << "The Cellpose extension is not installed in QuPath. Run install.cmd, then restart QuPath."
}
try {
    def ext = udm?.getExtensionsPath()
    if (ext != null) {
        def jars = []
        new File(ext.toString()).eachFileRecurse { f ->
            if (f.getName() ==~ /(?i)qupath-extension-cellpose.*\.jar/ && !f.getName().contains("javadoc"))
                jars << f.getAbsolutePath()
        }
        println (jars ? "  jar(s)            :\n" + jars.collect { "               ${it}" }.join("\n")
                      : "  jar(s)            : none under ${ext}")
    }
} catch (Throwable ignored) { }

println ""
println "MODEL WEIGHTS (downloaded on first use if absent)"
def models = new File(System.getProperty("user.home"), ".cellpose/models")
if (!models.exists()) {
    println "  [absent]  ${models} -- the first run downloads what it needs"
} else {
    def found = models.listFiles()?.findAll { it.isFile() }?.sort { it.getName() } ?: []
    println "  ${models}"
    found.each { println "             ${it.getName()}  (${(long) (it.length() / 1048576)} MB)" }
    if (found.isEmpty()) println "             (empty)"
}

// --- the verdict ---------------------------------------------------------------
println ""
println "=============================================================="
if (todo.isEmpty()) {
    println " Everything the pipeline needs was found. If a task still fails, the"
    println " message it prints is about something else -- copy it out in full."
} else {
    println " ${todo.size()} thing(s) to fix, most important first:"
    todo.eachWithIndex { t, i -> println "   ${i + 1}. ${t}" }
}
println "=============================================================="
println ""
