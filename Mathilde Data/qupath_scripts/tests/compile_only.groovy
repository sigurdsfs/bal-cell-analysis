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

new File("${BAL_SCRIPTS}").listFiles().findAll{it.name.endsWith(".groovy")}.each { f ->
  try { new GroovyShell(this.class.classLoader).parse(f.text); println "OK   ${f.name}" }
  catch (Exception e) { println "FAIL ${f.name}: ${e.message?.take(140)}" } }
