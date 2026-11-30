import static qupath.lib.scripting.QP.*
import javafx.application.Platform
import java.util.prefs.Preferences
import java.util.concurrent.CountDownLatch

// Where this harness lives, so it runs wherever the checkout is. These tests used to hold
// an absolute path to the development machine, which is why install.ps1 skipped them on any
// other computer: they would have failed on paths and told you nothing about the code.
def balSelf = (binding.hasVariable("qupath.script.file") ? binding.getVariable("qupath.script.file") : null) ?:
        System.getProperty("qupath.script.file")
if (balSelf == null)
    throw new IllegalStateException("Run this harness from its file, not pasted into the editor: " +
            "it finds the scripts relative to itself.")
def BAL_SCRIPTS = new File(balSelf.toString()).getCanonicalFile()
        .getParentFile().getParentFile().getAbsolutePath().replace('\\', '/')

def F = new File("${BAL_SCRIPTS}/qupath_bal_gui.groovy")
def stubbed = F.text.replace(".showAndWait()", ".with { Optional.empty() }")
def prefs = Preferences.userRoot().node("bal_segmentation")
def tasks = ["Segment cells", "Pair soma + nuclei into cells",
             "Convert selected objects (annotation <-> detection)", "Prepare training regions",
             "Train model on corrected regions",
             "Classify cells: explore (no labels yet)", "Classify cells: train classifier",
             "Classify cells: train on labelled corpus (all slides)",
             "Classify cells: predict", "Export labelled cells (segmentation + classifier)"]
def models = ["Cellpose cyto3 (whole cells)", "Cellpose cyto2 (whole cells)",
              "Cellpose-SAM (cpsam)", "Custom Cellpose model..."]
try { Platform.startup({ } as Runnable) } catch (IllegalStateException e) { }

int pass = 0, fail = 0
tasks.each { t -> models.each { mo ->
    prefs.put("task", t); prefs.put("model", mo); prefs.flush()
    def latch = new CountDownLatch(1); def err = null
    Platform.runLater({
        try {
            new GroovyShell(this.class.classLoader, new Binding()).evaluate(
                "import static qupath.lib.scripting.QP.*\nimport static qupath.lib.gui.scripting.QPEx.*\n" + stubbed)
        } catch (Throwable x) { err = x } finally { latch.countDown() }
    } as Runnable)
    latch.await()
    if (err) { fail++; println "FAIL  ${t} / ${mo}: ${err.class.simpleName}: ${err.message?.take(90)}" }
    else pass++
}}
println "\n${pass} combinations OK, ${fail} failed"
// leave the prefs in a sensible state
prefs.put("task", "Segment cells"); prefs.put("model", "Cellpose cyto3 (whole cells)"); prefs.flush()
