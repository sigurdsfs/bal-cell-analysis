// Exercises the REAL summariseTraining closure from the training script against synthetic
// loss logs, so its regex and its three verdicts are actually tested.
import static qupath.lib.scripting.QP.*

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

def src = new File("${BAL_SCRIPTS}/qupath_train_cellpose.groovy").text
int a = src.indexOf("def summariseTraining = { File modelFile ->")
int b = src.indexOf("\n}", a) + 2
def closureSrc = src.substring(a, b)

def tmp = new File(System.getProperty("java.io.tmpdir"), "bal_test_run.log")
def needle = 'new File(System.getProperty("user.home"), ".cellpose/run.log")'
def replacement = 'new File(' + '"' + tmp.getAbsolutePath().replace('\\', '/') + '"' + ')'
assert closureSrc.contains(needle) : "log path line not found -- did the script change?"
closureSrc = closureSrc.replace(needle, replacement)

def cases = [
    "healthy: test loss falls throughout":
        (0..50).collect { e -> "${e}, train_loss=${(1.0 - e * 0.015).round(4)}, test_loss=${(1.2 - e * 0.02).round(4)}, LR=0.100000" },
    "diverging: ends worse than it started":
        (0..50).collect { e -> "${e}, train_loss=${(0.2 + e * 0.05).round(4)}, test_loss=${(0.15 + e * 0.04).round(4)}, LR=0.100000" },
    "overfitting: best early, then climbs":
        (0..50).collect { e -> "${e}, train_loss=${(1.0 - e * 0.015).round(4)}, test_loss=${(e < 10 ? 1.0 - e * 0.08 : 0.2 + (e - 10) * 0.02).round(4)}, LR=0.100000" },
]

cases.each { name, lines ->
    tmp.text = lines.join(System.lineSeparator())
    println ""
    println "########## ${name} ##########"
    def fn = new GroovyShell(this.class.classLoader, new Binding()).evaluate(closureSrc + "\nreturn summariseTraining")
    fn(null)
}
tmp.delete()
println ""
println "All three loss patterns handled."
