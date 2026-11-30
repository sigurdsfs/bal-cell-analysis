/**
 * The pipeline works on a computer that is not this one.
 *
 * Every folder used to be a literal under one Windows account. On another machine the
 * override file was looked for at that same literal path, so it was never found, and every
 * path reverted to an account that did not exist -- which is what the error messages then
 * named. This builds a fake checkout somewhere else, loads bal_config.groovy from inside it,
 * and checks that what comes out points into the fake checkout instead.
 *
 * Needs no project and no image.
 */
import static qupath.lib.scripting.QP.*

def balSelf = (binding.hasVariable("qupath.script.file") ? binding.getVariable("qupath.script.file") : null) ?:
        System.getProperty("qupath.script.file")
if (balSelf == null)
    throw new IllegalStateException("Run this harness from its file: it finds the scripts relative to itself.")
def BAL_SCRIPTS = new File(balSelf.toString()).getCanonicalFile().getParentFile().getParentFile()

int pass = 0, fail = 0
def check = { String what, boolean ok, String got ->
    if (ok) { pass++; println "ok    ${what}" }
    else { fail++; println "FAIL  ${what}  -- got: ${got}" }
}

// --- a checkout somewhere this account has never put one ----------------------
def tmp = new File(System.getProperty("java.io.tmpdir"), "bal_portable_" + System.currentTimeMillis())
def fakeScripts = new File(tmp, "Mathilde Data/qupath_scripts")
fakeScripts.mkdirs()
new File(tmp, "Mathilde Data/bal_classify").mkdirs()
new File(tmp, "Mathilde Data/cellpose_ground_truth").mkdirs()
new File(fakeScripts, "bal_config.groovy").text = new File(BAL_SCRIPTS, "bal_config.groovy").text
def fakeRoot = tmp.getCanonicalPath().replace('\\', '/')

/** Load the copy in the fake checkout the way a script there would. */
def loadFake = {
    def b = new Binding()
    b.setVariable("BAL_CONFIG_DIR", fakeScripts.getCanonicalPath())
    return new GroovyShell(this.class.classLoader, b)
            .evaluate(new File(fakeScripts, "bal_config.groovy"))
}

println "=== a fresh checkout, no local override ==="
println "    pretending the project lives at ${fakeRoot}"
def cfg = loadFake()
check("projectRoot is the checkout that holds the config",
        cfg.projectRoot == fakeRoot, "${cfg.projectRoot}")
["balClassifyDir", "groundTruthDir", "zarrPath"].each { k ->
    check("${k} is inside it", cfg[k].toString().startsWith(fakeRoot), "${cfg[k]}")
}
// Not "does it mention this account" -- the fake checkout is under this account's temp
// folder, so it does. What must never happen is a path pointing back at the REAL checkout.
def realRoot = BAL_SCRIPTS.getCanonicalFile().getParentFile().getParentFile()
        .getCanonicalPath().replace('\\', '/').toLowerCase()
check("nothing points back at the real checkout",
        !["projectRoot", "balClassifyDir", "groundTruthDir", "zarrPath"].any {
            cfg[it].toString().replace('\\', '/').toLowerCase().startsWith(realRoot) },
        "realRoot=${realRoot} cfg=${cfg.subMap(['projectRoot', 'balClassifyDir', 'groundTruthDir', 'zarrPath'])}")
check("the conda environments are looked for under THIS account",
        cfg.pythonCellpose4.any { it.toString().startsWith(
                System.getProperty("user.home").replace('\\', '/')) },
        "${cfg.pythonCellpose4?.take(2)}")
check("and cellpose 3 gets its own list",
        cfg.pythonCellpose3.every { it.toString().contains("cellpose3") },
        "${cfg.pythonCellpose3?.take(2)}")

println "\n=== a local override copied from another computer ==="
// The trap this guards: install.ps1 writes this file, so a folder copied between machines
// carries the other machine's paths. Keeping them would point everything at nothing.
new File(fakeScripts, "bal_config.local.groovy").text = """
[
    pythonCellpose4 : ["C:/Users/nobody-at-all/envs/cellpose_seg/python.exe"],
    projectRoot     : "C:/Users/nobody-at-all/Desktop/Mathilde",
    balClassifyDir  : "C:/Users/nobody-at-all/Desktop/Mathilde/Mathilde Data/bal_classify",
    groundTruthDir  : "C:/Users/nobody-at-all/Desktop/Mathilde/Mathilde Data/cellpose_ground_truth",
]
"""
def stale = loadFake()
check("a projectRoot that does not exist is dropped for the derived one",
        stale.projectRoot == fakeRoot, "${stale.projectRoot}")
check("...and so is balClassifyDir",
        stale.balClassifyDir.toString().startsWith(fakeRoot), "${stale.balClassifyDir}")
check("the stale python path is kept, but the real candidates are appended after it",
        stale.pythonCellpose4.size() > 1 &&
                stale.pythonCellpose4[0].toString().contains("nobody-at-all") &&
                stale.pythonCellpose4.any { it.toString().startsWith(
                        System.getProperty("user.home").replace('\\', '/')) },
        "${stale.pythonCellpose4}")

println "\n=== a local override that is still valid is obeyed ==="
def elsewhere = new File(tmp, "elsewhere")
elsewhere.mkdirs()
new File(fakeScripts, "bal_config.local.groovy").text = """
[
    groundTruthDir : "${elsewhere.getCanonicalPath().replace('\\', '/')}",
]
"""
def good = loadFake()
check("a folder that exists overrides the derived default",
        good.groundTruthDir.toString() == elsewhere.getCanonicalPath().replace('\\', '/'),
        "${good.groundTruthDir}")

println "\n=== no script carries a path to one person's account ==="
// bal_config.groovy keeps the two development machines as LAST-RESORT candidates, after
// everything derived -- those lines are allowed; a path anywhere else is the bug returning.
def offenders = [:]
[BAL_SCRIPTS, new File(BAL_SCRIPTS, "tests")].each { dir ->
    dir.listFiles()?.findAll { it.getName().endsWith(".groovy") }?.each { f ->
        def bad = []
        f.text.readLines().eachWithIndex { line, i ->
            if (!(line =~ /(?i)C:\/Users\/(Labsfs|lababr)/)) return
            if (f.getName() == "bal_config.groovy" || f.getName() == "bal_config.local.groovy") return
            bad << "line ${i + 1}: ${line.trim().take(80)}"
        }
        if (bad) offenders[f.getName()] = bad
    }
}
check("no hard-coded account outside bal_config", offenders.isEmpty(),
        "${offenders.collect { k, v -> "\n        ${k}: ${v.join('; ')}" }.join()}")

// --- tidy up -------------------------------------------------------------------
tmp.deleteDir()
check("the temporary checkout was removed", !tmp.exists(), "${tmp}")

println ""
println "${pass} checks passed, ${fail} failed"
if (fail > 0) throw new IllegalStateException("${fail} check(s) failed")
