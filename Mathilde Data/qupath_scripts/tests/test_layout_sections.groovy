/**
 * The collapsible sections: they exist, and each task opens the ones it uses.
 *
 * The dialog outgrew the screen once already -- the training and classification controls
 * were below the fold and unreachable on a laptop. This checks the thing that prevents a
 * repeat: a task never leaves every section shut, and never opens one it cannot use.
 *
 * Headless-only: it reports expanded/collapsed state, not how tall the window really is.
 */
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
def SRC = F.text.replace("\r\n", "\n")        // CRLF files: normalise before anchoring
def stubbed = SRC.replace(".showAndWait()", ".with { REPORT(groupPanes); Optional.empty() }")

def prefs = Preferences.userRoot().node("bal_segmentation")
def savedTask = prefs.get("task", "Segment cells")
def savedModel = prefs.get("model", "Cellpose cyto3 (whole cells)")
try { Platform.startup({ } as Runnable) } catch (IllegalStateException e) { }

def run = { String task ->
    prefs.put("task", task)
    prefs.put("model", "Cellpose cyto3 (whole cells)")
    prefs.flush()
    def seen = [:]
    def err = null
    def latch = new CountDownLatch(1)
    def b = new Binding()
    b.setVariable("REPORT", { panes ->
        panes.each { title, tp -> seen[title] = tp.isExpanded() }
    })
    Platform.runLater({
        try {
            new GroovyShell(this.class.classLoader, b).evaluate(
                    "import static qupath.lib.scripting.QP.*\nimport static qupath.lib.gui.scripting.QPEx.*\n" + stubbed)
        } catch (Throwable x) { err = x } finally { latch.countDown() }
    } as Runnable)
    latch.await()
    if (err) throw err
    seen
}

int pass = 0, fail = 0
def check = { String what, boolean ok, String got ->
    if (ok) { pass++; println "ok    ${what}" }
    else { fail++; println "FAIL  ${what}  -- got: ${got}" }
}

def EXPECTED = [
    "Segment cells":
        ["Segmentation", "Resolution and tiling", "Measurements"],
    "Pair soma + nuclei into cells":
        ["Measurements"],
    "Convert selected objects (annotation <-> detection)":
        ["Convert objects"],
    "Prepare training regions":
        ["Training regions"],
    "Train model on corrected regions":
        ["Fine-tuning", "Ground truth"],
    "Export labelled cells (segmentation + classifier)":
        ["Ground truth"],
    "Classify cells: explore (no labels yet)":
        ["Classification"],
    // Compare reads the corpus crops, so it needs that folder field too.
    "Classify cells: compare models (which one to use)":
        ["Classification", "Ground truth"],
    "Classify cells: train classifier":
        ["Classification"],
    // The corpus task reads the crops folder, which lives in the Ground truth section.
    "Classify cells: train on labelled corpus (all slides)":
        ["Classification", "Ground truth"],
    "Classify cells: predict":
        ["Classification"],
]

def allSections = null
EXPECTED.each { task, wanted ->
    def seen = run(task)
    if (allSections == null) {
        allSections = seen.keySet()
        println "sections: ${allSections.join(', ')}"
        println ""
    }
    def open = seen.findAll { k, v -> v }.keySet()
    check("'${task.take(38)}' opens exactly ${wanted}",
            open as Set == wanted as Set, "open=${open}")
    check("...and leaves something open", !open.isEmpty(), "open=${open}")
}

prefs.put("task", savedTask); prefs.put("model", savedModel); prefs.flush()
println ""
println "${pass} checks passed, ${fail} failed"
if (fail > 0) throw new IllegalStateException("${fail} check(s) failed")
