# Working on this project

Read `README.md` first for what the project is. This file is about *editing* it: the
conventions, the traps, and how to test. Most entries here cost hours to discover.

---

## Non-negotiables

**Test by running, not by compiling.** Groovy resolves names at runtime, so
`new GroovyShell().parse(text)` accepts code that crashes on the user's first click. Two
real examples that passed compilation: a closure using a variable defined 10 lines below it,
and `Dialogs.promptForFile(...)`, which does not exist. Use the harnesses below.

**Verify against the source, not memory.** The QuPath and BIOP APIs are not what you expect.
When unsure, read the actual source:
- QuPath: `https://raw.githubusercontent.com/qupath/qupath/v0.7.0/<path>`
- Cellpose extension: `https://raw.githubusercontent.com/BIOP/qupath-extension-cellpose/v0.12.1/src/main/java/qupath/ext/biop/cellpose/<Class>.java`
- Installed Python: read the package under `.../envs/<env>/Lib/site-packages/cellpose/`

**Say what was not tested.** Several paths cannot be exercised headlessly (below). When
handing work over, name them rather than implying everything was verified.

---

## How to test

The harnesses live in `Mathilde Data/qupath_scripts/tests/`. Run with:

```bash
"/c/Users/Labsfs/AppData/Local/QuPath-0.7.0/QuPath-0.7.0 (console).exe" script <file.groovy>
# add  -p "<project>/project.qpproj" -i "Image_BAL_#2.vsi - 40x_BF_01"  when an image is needed
```

| Harness | Checks |
|---|---|
| `compile_only.groovy` | every script parses (necessary, never sufficient) |
| `test_gui_all.groovy` | **runs** the dialog's setup + `syncEnabled()` for all 7 tasks x 5 models |
| `test_bounds.groovy` | every value the dialog writes into a field passes its own validation |
| `test_api_calls.groovy` | every `Dialogs.*` / `FileChoosers.*` call actually exists |
| `test_custom_model.groovy` | a custom model is known at *selection* time: diameter, training defaults, Browse |
| `test_config_block.groovy` | every script that reads `CFG` declares it **in its own body**, before use |
| `test_pre_combination.groovy` | every `PRE` + worker pair compiles **as one script**, which is how it runs |
| `test_nucleus_pass.groovy` | the nucleus pass, and that `Output type = Cells` needs it |
| `test_layout_sections.groovy` | each task opens exactly the collapsible sections it uses |
| `test_convert_objects.groovy` | annotation ⇄ detection: class, name, measurements, **ID**, nesting, nucleus split (builds its own image — needs no project) |
| `test_crop_styles.groovy` | the classifier's crops: the neighbour goes, the cell stays, the fill looks like slide, both exporters use the same maker (needs no project) |
| `test_export_labels.groovy` | the single export: classified cells stay in the masks, each half runs alone, soma and nucleus corpora stay separate, and **only temp folders are written** (needs a project) |
| `test_prune2.groovy` | checkpoint pruning, including the log being wiped mid-run |
| `test_summary2.groovy` | training-loss verdicts against synthetic curves |
| `test_corpus_multislide.groovy` | corpus prefixing, per-slide counts, train/test overlap |
| `test_region_boundary.groovy` | a cell crossing a region edge: kept **whole**, owned by **one** region, and never claimed away from a Training rectangle (needs no project) |
| `test_classifier_fields.groovy` | the two classifier boxes: the right one is live per task, never both, and a typed name resolves to a `.joblib` path |
| `test_default_model.groovy` | the default soma model, and that a **remembered** model does not hide a change to it (needs no project) |
| `test_portable_paths.groovy` | **the project runs on someone else’s computer**: a checkout somewhere else resolves to itself, a stale override is dropped, and no script names a Windows account (needs no project) |
| `test_seg_class_filter.groovy` | the mask class filter: only the ticked classes get in, masks stay **instance**-labelled, and a filtered export **cannot overwrite** the real ground truth (builds its own image — needs no project) |
| `test_predict_confidence.groovy` | the confidence rule on import: `applied` beats `prediction`, both confidence numbers arrive as measurements, and an old predictions.csv still works (builds its own image — needs no project) |
| `test_notebook_parity.groovy` | **QuPath vs the notebook** on the benchmark region (needs a project) |

**JavaFX initialises headlessly here.** `Platform.startup{}`, then evaluate the GUI script
with `.showAndWait()` replaced by `.with { Optional.empty() }` inside `Platform.runLater`.
Drive the branches by writing to the prefs node (`task`, `model`) before each run.

**Paths live in `bal_config.groovy`, and they are DERIVED rather than written.** It works out
the checkout from where it sits — `BAL_CONFIG_DIR`, which whoever loads it must set, else
QuPath’s own scripts folder made canonical so the junction resolves to the real folder — and
builds every path from that. So add a key there, and read it as
`CFG.key ?: balRepoDir("Mathilde Data/...")`. **Never fall back to a literal path**: that is
what broke the second machine. `bal_config.local.groovy` (git-ignored, written by
`install.ps1`) still overrides key by key, but a folder in it that does not exist is now
dropped in favour of the derived one, and the python lists are appended to rather than
replaced — that file travels with a copied project folder, and otherwise aims the whole
pipeline at an account that is not there. `qupath_check_paths.groovy` prints what resolved;
`test_portable_paths.groovy` is the guard.

### What cannot be tested headlessly

- **Cellpose training and ground-truth export** — `saveTrainingImages()` calls
  `QPEx.getQuPath().getProject()`, null on the CLI. GUI only.
- **The dialog's visual layout**, and anything after the OK button in a real session.
- **Any file chooser actually opening** — so the custom-model picker firing when the model
  dropdown changes, and the dropdown reverting when you cancel it, are GUI-only.
  `test_custom_model.groovy` covers the state either outcome leaves behind, not the click.
- Always say so when handing over.

---

## Architecture

**One dialog, thin workers.** `qupath_bal_gui.groovy` collects settings and passes them as
`BAL_*` binding variables, then `evaluate()`s a worker script. Every worker also runs
standalone with its own defaults via `binding.hasVariable('BAL_X') ? BAL_X : <default>`.
Keep it that way: no logic duplicated between GUI and worker.

```
qupath_bal_gui.groovy
├── qupath_cellpose_detection.groovy    cellpose (cpsam / cyto3 / cyto2 / custom)
├── qupath_cells_with_nuclei.groovy     soma + nuclei (both Cellpose) -> cell objects
├── qupath_cell_features.groovy         all per-cell measurements
├── qupath_prepare_training.groovy      Training/Validation rectangles
├── qupath_export_labels.groovy     masks AND classifier crops, a tick box each
├── qupath_train_cellpose.groovy        fine-tuning (+ checkpoint pruning)
├── qupath_convert_objects.groovy       annotation <-> detection, in place
├── qupath_classify_cells.groovy        drives the Python classifier
└── qupath_batch_slides.groovy          the whole pipeline over every image in a project
        └── bal_classify/embed_cells.py + classify_cells.py

Shared, evaluated rather than run: `bal_config.groovy` (paths and settings),
`bal_regions.groovy` (**which region owns a cell at a boundary**, and how large a padded
tissue block may be — used by `qupath_cellpose_detection.groovy` and
`qupath_tissue_annotation.groovy`) and
`bal_crops.groovy` (**how a cell becomes a crop** — used by both
`qupath_export_cells.groovy`, which cuts the crops the classifier is applied to, and
`qupath_export_labels.groovy`, which cuts the ones it is trained on).
```

Standalone helpers: `qupath_check_paths.groovy` (**run this first** when a message names a
folder nobody recognises: every path resolved here, both environments with their versions,
and what to fix), `qupath_test_region.groovy` (benchmark regions),
`qupath_compare_models.groovy`, `qupath_check_training_setup.groovy`,
`qupath_setup_classes.groovy`, `qupath_export_cells.groovy`, `qupath_tissue_annotation.groovy`.

**The dialog has two classifier boxes, the worker has one `--model`.** Training writes a file
that need not exist yet; predicting reads one that must. The GUI is the only place that knows
the task, so it picks which box to send and passes a single `BAL_CLASSIFIER` — which keeps
`qupath_classify_cells.groovy` runnable standalone. A typed bare name is resolved against
`bal_classify/` and given a `.joblib` extension by `resolveModelPath` in the GUI.

**`evaluate()` does not inherit QuPath's default imports.** Prepend the `PRE` block
(see any worker-calling script) or you get `No such property: ROIs`.

**`PRE` is imports and nothing else.** It is concatenated with the worker, so the two share
one scope: a `def` in `PRE` collides with the same `def` in every worker that has it.
`qupath_classify_cells.groovy` carried a `def CFG` in its `PRE` and the combination failed
to compile — which is why no classify task ever reached the embedding step, while both
files parsed fine on their own. `test_pre_combination.groovy` compiles every pair.

---

## Traps

### QuPath

- **The class list belongs to the WINDOW, not the project.** Edit
  `getQuPath().getAvailablePathClasses()` on the FX thread; QuPath syncs window → project on
  save and will overwrite anything written straight into the project. Classes persist in
  `<project>/classifiers/classes.json`, not `project.qpproj`.
- **Nothing may assume where the scripts are.** A script learns its own folder from the
  binding variable `qupath.script.file`; a worker the dialog `evaluate()`s sees the dialog’s
  path, which is the same folder. QuPath’s own scripts folder is
  `UserDirectoryManager.getInstance().getScriptsDirectoryPath()` — use that, not
  `user.home + "/QuPath/v0.7/scripts"`, which is only the default, and call
  `getCanonicalPath()` so the junction resolves to the checkout. The old guess plus a
  literal fallback meant that on a machine whose user directory had moved, every path
  reverted to the development account and the error named a stranger’s home folder.
- **`test_notebook_parity.groovy` must run with `BAL_REGION_PAD_UM = 0`.** The notebook
  segments the bare 1024 px tile, so its edge cells are clipped. With padding on, the
  comparison measures that deliberate difference and reports drift that is not there:
  measured 99 cells and 51.9 µm² mean area against the notebook’s 107 and 46.6 (7.5% and
  11.2% out), where padding off gives 106 and 47.4 — 0.9% and 1.7%, everything in tolerance.
- **`NaN > 0` is TRUE in Groovy.** `>` on a `Double` goes through `compareTo`, which orders
  NaN above every number, so the natural guard `if (!(downsample > 0)) downsample = 1.0`
  lets NaN straight through. An image with no pixel-size metadata gives exactly that, the
  region request is built with `downsample=NaN`, and every write then fails with "No
  compatible writer found" — a message that mentions neither NaN nor pixel sizes. Test for
  it by name: `Double.isNaN(x)`. Fixed in `qupath_export_labels.groovy`; the same pattern
  with `?:` is still in `qupath_cellpose_detection.groovy` and `qupath_tissue_annotation.groovy`,
  where NaN is truthy and so survives the elvis operator too.
- **A class-filtered mask must never land in the corpus.** The patch filename does not
  record the filter, so it would overwrite the full ground truth for that region with one
  missing most of its cells. `qupath_export_labels.groovy` forces filtered output into
  `<corpus>/by_class/`, and `test_seg_class_filter.groovy` guards it.
- **File pickers are on `FileChoosers`, not `Dialogs`.**
- **A script's own path** is the binding variable `qupath.script.file`.
- **Saved preferences beat new defaults.** Bump `DEFAULTS_VERSION` in the GUI when a default
  changes, or nobody who has run the dialog will see it.
- **Scripts reach QuPath via directory junctions** (`mklink /J`). Never publish with
  hard links: Edit/Write replace the inode and the menu copy silently goes stale.
- **Script files are CRLF.** Splitting source on `"\n\n"` fails; anchor on text.
- **The dialog is a `ScrollPane` of `TitledPane` sections, not one grid.** It outgrew the
  screen once and the lower half was unreachable. Add a control to a section's grid via
  `addTo/rightTo/wideTo`, and mark the section relevant for its tasks in `groupRelevant`
  inside `syncEnabled` — sections open and close on task change only, so a section nobody
  claims stays shut and the control looks missing.
- **The `def CFG` inside a `PRE` string declares nothing in the script holding it.** That
  copy is prepended to the SUB-scripts it evaluates. A worker that reads `CFG` needs its own
  block too, above the first use — `qupath_classify_cells.groovy` shipped without one and
  died with `No such property: CFG` the first time anyone ran a classify task.
  `test_config_block.groovy` guards this now.
- **In Groovy, `replaceAll(pattern) { it }` passes the WHOLE match** when the pattern has no
  capture groups, so `it[0]` is its first *character*, not the match. In a line-preserving
  comment stripper that silently shifts every reported line number.
- **Replacing an object is `hierarchy.insertPathObjects(...)`, never `addObjects(...)`.**
  `addObjects` hangs everything off the ROOT, so objects rebuilt inside a tissue annotation
  jump out of it; `insert` places each one under whatever contains it. Remove the originals
  with `removeObjects(objs, true)` — `keepChildren` false silently takes their children too.
- **Carry the object ID across a rebuild** (`out.setID(src.getID())`, which QuPath's own
  `transformObject` does). `bal_classify/predictions.csv` is joined back onto cells BY ID, so
  a new UUID orphans every prediction. `PathObjectTools.createLike` does *not* keep it.
- **Never copy `isLocked()` onto a new annotation.** A locked annotation ignores the brush
  with no message at all, which defeats the only reason to make one.

### Cellpose extension

- **It tiles each annotation's BOUNDING BOX**, not its shape. A scattered tissue outline is
  therefore no cheaper than the whole slide.
- **`constrainToParent` defaults to TRUE, which CLIPS every cell to the region edge** and
  keeps it — a half cell enters the data as a whole cell with a truncated area, diameter and
  `nc_ratio`, and nothing marks it. `build()` also forces `padding` to 0 whenever it is true,
  so the only way to get the padding is the two-argument `constrainToParent(false, padUm)`.
  Do **not** reach for `excludeEdges()`: all it does is set `constrainToParent = true`, and
  `Cellpose2D` has no `excludeEdges` field at all.
- **Padding the region is only half the fix — alone it DOUBLES every edge cell**, because
  both neighbours then see it and each produces a whole copy. `bal_regions.groovy` gives each
  cell to the region holding its centroid. Blocks tile the slide without overlapping, so
  centroids partition it exactly.
- **Padding is tiled too, so it costs a whole extra row AND column of tiles** unless the
  padded extent lands on the tile grid. Measured on this slide: 4096 px blocks + 146 px of
  padding = 25 tiles per block, 3400 tiles, 170 min; refit the block to 3804 and it is 16
  tiles per block, 2592 tiles, 130 min, against 2176 tiles / 109 min unpadded. So the fix
  costs 19%, and forgetting to refit costs 56%. `fitBlockSize` does the refit;
  `qupath_tissue_annotation.groovy` calls it. **Padding also inverts the old block-size
  advice**: small blocks each pay for their own ring, so 1756 px blocks + padding came to
  2868 tiles — worse than segmenting the whole slide.
- **Tile overlap is `diameter × 2`, or 60 px when no diameter is given** — which is the cpsam
  path, since cpsam is scale-free and gets diameter 0. Each tile is grown by `overlap` on
  every side, so a cell is whole in some tile only while its bounding box is ≤ 2 × overlap.
  At 120 px that loses an estimated 0.36% of cells here; `.setOverlap(116)` removes it for
  21% more pixels per tile. Not currently enabled.
- **Training reads each image's SAVED data.** Unsaved rectangles produce
  "Found 0 Training objects" and then `ERROR: no files in --dir folder`.
- **Ground truth = rectangle classed `Training`/`Validation`.** The extension's own exporter
  builds its mask with `useFilter(o -> o.getPathClass() == null)`, so a cell you classify
  "Macrophage" is dropped from the mask while its pixels stay in the image — taught as
  background. **`qupath_export_labels.groovy` avoids this** by writing the masks itself with
  the opposite filter (exclude only the Training/Validation rectangles), so one labelled set
  serves both segmentation and classification. It is now the **only** export, with a tick box
  and a folder per half. `qupath_export_training_data.groovy` is retired for this reason and
  no longer reachable from the dialog; it is kept only because it walks every image in a
  project in one run, and it is safe only when no cell carries a cell-type class.
- **`moveRenameAndReturnModelFile` returns the FIRST file in `<train>/models`, not the newest.**
  Clear that folder before training or you get a model from days ago.
- **`saveTrainingImages()` only runs when `cleanTrainingDir` is set, and cleaning erases the
  folder first.** That is why export and training are separate steps for the corpus.
- **A QC prediction runs INSIDE `train()`** and overwrites `~/.cellpose/run.log`. Capture
  losses while training runs; never rely on reading the log afterwards.

### Cellpose itself

- **Three different default sets, and the learning rate must match the optimiser:**

  | entry point | optimiser | lr | weight decay | epochs |
  |---|---|---|---|---|
  | Python API | RAdam/AdamW | 0.005 | 1e-5 | 2000 |
  | CLI (what the extension uses) | SGD | 0.2 | 1e-5 | 500 |
  | GUI training dialog (fine-tuning) | SGD | 0.1 | 1e-4 | 100 |

- **cellpose 4 (cpsam) is different again**: lr **1e-5**, weight decay **0.1**, AdamW.
  It is a 304M-parameter transformer; cyto3 is a 6.6M UNet. Using cyto3's rate on cpsam is
  10,000x too high and the loss climbs from epoch 1.
- **cellpose 4 runs cpsam in bfloat16 on any GPU, and its CLI cannot turn that off.** A GPU
  below Ampere (compute < 8.0) fails every tile with `CUBLAS_STATUS_NOT_SUPPORTED ...
  CUDA_R_16BF`, and the extension then reports **0 cells, not an error**. Seen on a Quadro
  K2200 (compute 5.0, 4 GB). `patch_cellpose_bf16.py` makes such GPUs use float32 (one line
  of `cellpose/models.py`; `install.ps1` re-applies it). Measured in float32 on the K2200:
  64–71 s per 1143 px tile, 3.0 GB peak VRAM. Training already converts to float32 itself,
  but 304M parameters with AdamW will likely not fit in 4 GB — untested.
- **`diameter` rescales the image** by `diam_mean/diameter` (30 for cyto models). cpsam is
  scale-free and ignores it. A fine-tuned model stores its own `diam_labels` — pass 0 to use it.
- **Only the LAST epoch is saved**, never the best; `test_losses` is tracked but unused.
  cellpose 3's CLI has no `--save_each`; cellpose 4's does.
- **Exported `_masks.tif` are non-contiguous** (e.g. 113 labels numbered to 546) and look
  black in a viewer (uint16 labels in a 0-65535 range). `relabel_sequential` before scoring,
  or `cellpose.metrics` counts phantom objects and recall collapses.
- `_cp_masks.tif` is cellpose's own prediction, **not** ground truth.

### Python

- Parquet round-trips as **Arrow-backed columns**; `.values` then breaks sklearn indexing.
  Use `.to_numpy(dtype=float)` / `.astype(str).to_numpy()`.
- Do not name scratch files after stdlib modules (`types.py`, `inspect.py`).

### The classifier

- **`predict` fits nothing.** It loads the estimator, scaler, class list and confidence
  floor out of the .joblib. The export step that runs first used to announce that the
  labelled cells "become the training set" in every mode, which read as though predict
  retrained on them; that line is now mode-aware.
- **The decision rule is argmax, then a floor.** Below `BAL_MIN_CONFIDENCE` (0.60) the
  cell is set to `Uncertain` rather than its best guess. `predictions.csv` carries
  `prediction` (the argmax), `applied` (what went on the cell), `probability`, `margin`
  and one `p_<class>` column each; the import honours `applied` when present and falls
  back to `prediction`, so an older file still loads.
- **Read macro recall, never accuracy.** The corpus is 39x imbalanced (11,553 neutrophils
  to 294 eosinophils). Measured with logistic regression, 3-fold: weighting rare classes
  gives macro recall 0.856 and worst-class 0.556, no correction gives 0.821 and 0.481 —
  while accuracy is 0.974 against 0.975, i.e. it cannot see the difference at all.
- **Scaling and oversampling belong INSIDE the cross-validation fold.** Fitting the scaler
  over every labelled cell first lets each fold’s test cells shape the mean and variance
  their own features are measured against, and oversampling first puts copies of one cell
  on both sides of the split. `cross_validate()` in classify_cells.py does both per fold.

- **Phikon-v2 is never trained.** It is a fixed instrument: 128 px crop in, 1024 numbers
  out. What is saved and loaded is the logistic regression on top, with its scaler —
  refitting it takes a second, so there is no warm start and `train` always starts over.
  **The labels accumulate, not the model**: that is what `crops/` is for.
- **`embed_cells.py --geojson` reads pixels from one hard-coded zarr** of slide #2. On any
  other image the coordinates are clamped into that zarr's bounds and you embed unrelated
  tissue with no error. Use `--manifest` (crops cut by QuPath from the open image). The
  flag is kept only so old command lines still run, and it now warns.
- **`predict` scores every cell it is given, including ones you classified by hand**, and
  the import applies predictions by ID — so without the `--overwrite` guard it replaces
  hand labels with guesses and nothing afterwards tells them apart. `train` never had this
  problem: it only predicts the unlabelled ones.
- **A crop with a neighbour in it embeds that neighbour.** The CLS token summarises the
  whole window, and on this slide a median of **37%** of each 128 px window was other
  cells. `bal_crops.groovy` paints them out. Training and inference crops must be made the
  same way: the style is recorded per crop in `labels.csv`, in the manifest and in the
  saved model, and a mismatch is refused rather than scored.
- **Appending a column to `labels.csv` shifts every row already in it** unless the old rows
  are remapped by column name. Writing the new header above old 5-column rows made `x` be
  read as the crop style — which surfaced as "the corpus holds crops made 26 different
  ways". `test_crop_styles.groovy` covers the migration.

---

## Domain facts that changed decisions

- **Cells are ~58 px (7.8 µm).** That is the diameter for cyto2/cyto3.
- **BAL lymphocyte nuclei fill 85–98% of the cell.** Never reject a nucleus for being large —
  an early "nucleus > 95% of cell is a bad match" rule discarded exactly the lymphocytes.
- **Measure eosin as red − green, not red − blue.** In MGG eosin renders magenta; a red-vs-blue
  test reports zero eosin everywhere and led to a wrong conclusion about the stain.
- **Nuclei come from Cellpose's `nuclei` model, not InstanSeg.** InstanSeg cannot be
  fine-tuned from QuPath, so a bad nucleus mask could be seen and never fixed. Its own
  0.5 µm/px also made nucleus ≈ cell here, gutting `nc_ratio` (IQR 0.18 vs 0.48 at
  0.25 µm/px). `qupath_instanseg_detection.groovy` is still on disk and still runs
  standalone, but nothing in the dialog reaches it.
- **The `nuclei` model has `diam_mean` 17, where the cyto models use 30.** Give it the
  nucleus size, not the cell size, or it rescales by the wrong factor.
- **`Output type = Cells` without a real nucleus is a trap, and the dialog now forbids it.**
  The inner boundary would be the soma and the outer an invented ring, making `nc_ratio`
  a function of diameter that runs *backwards* against the real one: measured 0.445 for a
  7.8 µm cell and 0.779 for a 30 µm one, where real lymphocytes are 0.8+ and macrophages
  0.3–0.5.
- **Class `Nucleus` marks a nucleus annotation; everything else that is not a
  Training/Validation rectangle is a soma.** Soma and nucleus ground truth are separate
  corpora over the same pixels — soma at `<corpus>/train|test`, nuclei at
  `<corpus>/nuclei/train|test`. Letting a nucleus into a soma mask puts a second, smaller
  object inside every cell and poisons the corpus with no error anywhere.
- **Never "solve" a boundary by dropping the cells that touch it.** The chance of touching a
  4096 px block edge grows with the cell, because a bigger cell reaches further past the
  line: 2.8% for a 58 px lymphocyte, 5.0% for the 103 px median cell, 8.3% for the largest
  173 px macrophage. Excluding edge-touching cells therefore removes **2.9x as many
  macrophages as lymphocytes** and tilts the differential count, which is the one number
  this pipeline exists to produce. Recover the cell instead.
- **A Training/Validation region is a counting frame's opposite.** Ownership rules must not
  apply to it: a cell whose pixels are in a ground-truth mask but whose label was dropped is
  taught to Cellpose as background. `bal_regions.groovy` keeps everything that reaches one.
- **Always run the diameter-matched control before claiming a fine-tune helped.** Stock cyto3
  at diameter 98 matched the "improved" fine-tuned model exactly — the gain was scale, not learning.
- **Check which field of view a measurement came from.** The overview series covers the whole
  49 x 25 mm slide; the 40x series is a 7.6 x 7.2 mm crop. Mixing them produced a wrong
  tissue-coverage estimate and a wrong runtime plan.

---

## Editing USER_GUIDE.docx

The guide exists twice: `USER_GUIDE.md` and `USER_GUIDE.docx`, which holds the user’s own
pasted screenshots. Change both, and never rebuild the .docx from the .md — that would
throw the screenshots away. Edit `word/document.xml` in an unpacked copy and repack it,
copying every other part byte-for-byte.

- **Restore the `<w:document>` start tag after any ElementTree round-trip.** ET emits an
  `xmlns:` declaration only for a namespace something in the tree *uses*. The root here
  declares `w14`, `w15` and `w16se` and names them in `mc:Ignorable`, but nothing in the
  body uses them — so ET drops the three declarations and leaves `mc:Ignorable` naming
  prefixes that no longer exist. **Word then refuses the file as damaged**, and nothing in
  the usual checks notices: the zip is intact, every part parses, the images are
  byte-identical. Every copy written between 2026-11-13 and 2026-12-03 was unopenable for
  this reason alone. Splice the full start tag back in, and keep `standalone="yes"` in the
  XML declaration.
- **Open the result in Word before claiming it works.** `Documents.Open` through COM is the
  only check that catches this; `ExportAsFixedFormat` then gives a PDF to look at.
  `scripts/office/validate.py` from the docx skill catches it too, and is faster.
- **Formatting comes from a template paragraph chosen by style, not from the anchor.**
  Cloning the paragraph an insertion lands next to inherits that paragraph’s formatting:
  anchoring body text after a caption produced centred italic grey text, and after a bullet
  that pins `sz=19` produced 9.5 pt text. The anchor decides where; the style decides how.
- **Inline code is plain text in body prose here, Consolas in bullets and listings.** Match
  the neighbourhood rather than imposing one rule.

## Conventions

- Comments explain **why**, especially where the code looks odd because an API is odd.
  Write the reason, not the mechanism.
- Console output is for a working scientist: say what happened, what it means, and what to
  do next. Warn about the specific failure that is likely, not generic advice.
- Validate inputs in the GUI and fail with a message naming the fix.
- Prefer failing safe: when information is missing, do nothing rather than guess (the
  checkpoint pruner deletes nothing when it has no loss data).
- Record every measured number in the message to the user; they are the evidence future
  decisions rest on.
