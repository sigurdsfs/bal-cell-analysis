// The confidence rule, on the QuPath side: what predictions.csv says is applied, what
// lands on the cell, and what the cell can be sorted by afterwards.
//
// The rule has two halves. classify_cells.py picks the most likely class (argmax) and then,
// below the confidence floor, puts 'Uncertain' in the `applied` column instead. This script
// is the half that reads that back: it must honour `applied` rather than `prediction`, carry
// both confidence numbers in as measurements, and still work on a predictions.csv written
// before any of those columns existed.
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

int pass = 0, fail = 0
def check = { String what, boolean ok, String detail = "" ->
    if (ok) pass++ else fail++
    println "  ${ok ? 'ok  ' : 'FAIL'} ${what}${!ok && detail ? '  -- got: ' + detail : ''}"
}

def TMP = new File(System.getProperty("java.io.tmpdir"), "bal_predict_conf")
if (TMP.exists()) TMP.deleteDir()
TMP.mkdirs()

def server = new WrappedBufferedImageServer("confidence-test",
        new BufferedImage(300, 300, BufferedImage.TYPE_INT_RGB))
def imageData = new ImageData<BufferedImage>(server)
setBatchProjectAndImage(null, imageData)
if (getCurrentHierarchy() == null) { println "FAIL  the synthetic image did not take"; return }
def PLANE = ImagePlane.getDefaultPlane()

// --- four detections, so there is something to apply predictions to ----------
removeAllObjects()
def cells = []
(0..3).each { i ->
    def d = PathObjects.createDetectionObject(ROIs.createRectangleROI(20 * i + 10, 20, 15, 15, PLANE))
    addObject(d)
    cells << d
}
fireHierarchyUpdate()
def ids = cells.collect { it.getID().toString() }
println "SETUP: ${cells.size()} detections"

def runImport = { String csv ->
    new File(TMP, "predictions.csv").text = csv
    cells.each { it.setPathClass(null) }
    fireHierarchyUpdate()
    BAL_CELLS_DIR = TMP.getAbsolutePath()
    BAL_EXPORT_MODE = 'IMPORT'
    evaluate(PRE + new File(DIR, "qupath_export_cells.groovy").text)
}
def classOf = { int i -> cells[i].getPathClass()?.toString() }
def measOf = { int i, String name ->
    def ml = cells[i].getMeasurementList()
    ml.containsKey(name) ? ml.get(name) : null
}
// QuPath stores measurements as 32-bit floats, so 0.9712 comes back as 0.97119998...
// Comparing those exactly tests the float format, not the import.
def near = { Object got, double want ->
    got != null && Math.abs((got as double) - want) < 1e-6
}

// --- 1. the floor sends the unsure ones to Uncertain -------------------------
println ""
println "=== applied beats prediction ==="
runImport("""id,prediction,probability,margin,applied
${ids[0]},Macrophage,0.9712,0.9100,Macrophage
${ids[1]},Eosinophil,0.4200,0.0300,Uncertain
${ids[2]},Lymphocyte,0.8800,0.1000,Lymphocyte
${ids[3]},Neutrophil,0.5900,0.4000,Uncertain
""")
check("a confident call is applied as itself", classOf(0) == "Macrophage", "${classOf(0)}")
check("a call under the floor becomes Uncertain, NOT its argmax class",
        classOf(1) == "Uncertain", "${classOf(1)}")
check("0.59 under a 0.60 floor is Uncertain too", classOf(3) == "Uncertain", "${classOf(3)}")
check("the class in `prediction` is not what got applied", classOf(1) != "Eosinophil")
check("probability came in as a measurement", near(measOf(0, "prediction_probability"), 0.9712d),
        "${measOf(0, 'prediction_probability')}")
check("margin came in as a measurement", near(measOf(0, "prediction_margin"), 0.91d),
        "${measOf(0, 'prediction_margin')}")
check("the Uncertain cell still carries its probability, so it can be sorted on",
        near(measOf(1, "prediction_probability"), 0.42d), "${measOf(1, 'prediction_probability')}")

// --- 2. a file from before the floor existed ---------------------------------
println ""
println "=== an old predictions.csv (no applied, no margin) ==="
runImport("""id,prediction,probability
${ids[0]},Macrophage,0.9712
${ids[1]},Eosinophil,0.4200
""")
check("without an `applied` column the argmax class is used, as it always was",
        classOf(0) == "Macrophage" && classOf(1) == "Eosinophil",
        "${classOf(0)} / ${classOf(1)}")
check("a low probability is applied anyway when the file has no floor",
        classOf(1) == "Eosinophil", "${classOf(1)}")
check("probability still arrives", near(measOf(0, "prediction_probability"), 0.9712d),
        "${measOf(0, 'prediction_probability')}")
check("a margin left over from the previous import is cleared, not kept",
        measOf(0, "prediction_margin") == null,
        "${measOf(0, 'prediction_margin')}")

// --- 3. the per-class probability columns do not confuse the reader ----------
println ""
println "=== the full file, with one column per class ==="
runImport("""id,prediction,probability,margin,applied,p_Eosinophil,p_Lymphocyte,p_Macrophage
${ids[0]},Macrophage,0.7000,0.4000,Macrophage,0.1000,0.2000,0.7000
${ids[1]},Lymphocyte,0.5000,0.1000,Uncertain,0.1000,0.5000,0.4000
""")
check("extra p_<class> columns are ignored, not misread as the class",
        classOf(0) == "Macrophage" && classOf(1) == "Uncertain",
        "${classOf(0)} / ${classOf(1)}")
check("probability is still read from the right column",
        near(measOf(0, "prediction_probability"), 0.7d), "${measOf(0, 'prediction_probability')}")

TMP.deleteDir()
resetBatchProjectAndImage()
println ""
println "${pass} checks passed, ${fail} failed"
if (fail > 0) throw new IllegalStateException("${fail} check(s) failed")
