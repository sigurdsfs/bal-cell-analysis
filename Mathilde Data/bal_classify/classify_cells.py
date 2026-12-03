"""Turn cell embeddings into cell-type predictions.

Four modes, matching how much labelling has been done:

  explore  -- no labels yet. Clusters the embeddings and writes a montage per cluster so
              you can see what each one contains and name it. This is the cheap way to
              find out what cell types are actually on the slide before labelling anything.

  compare  -- labels exist, and you want to know WHICH classifier to use. Cross-validates
              every estimator against every balancing strategy and prints one table, with
              macro recall first because that is what rare cell types live or die by.
              Fits nothing permanent and saves no model.

  train    -- labels exist. Fits one estimator on the embeddings, reports honest
              cross-validated per-class scores, saves the classifier, and writes
              predictions.csv for every UNLABELLED cell. Point --cells at corpus.parquet
              to train on the labels pooled from every slide instead of just the open image.

  predict  -- applies a saved classifier. NOTHING IS FITTED: the estimator, the scaler, the
              class list and the decision rule all come out of the .joblib exactly as
              'train' left them. Cells that already carry a hand-set class are left alone
              unless --overwrite, because predictions are applied back in QuPath by ID and
              would otherwise replace a label with a guess.

Training is always a fresh fit, never a resume: nothing is carried over from the saved
file, so adding labels means re-running 'train' over ALL of them. The labels accumulate
(in crops/ via qupath_export_labels.groovy), not the model.

Per-class recall matters more than accuracy here: BAL is macrophage-dominant, so a model
that never predicts "eosinophil" can still look 90% accurate. Everything below -- the
default class_weight, the balance options, the ranking in 'compare' -- follows from that.

    python classify_cells.py explore --cells cells.parquet
    python classify_cells.py compare --cells corpus.parquet
    python classify_cells.py train   --cells corpus.parquet --estimator rf
    python classify_cells.py predict --cells cells.parquet  --min-confidence 0.6
"""

import argparse
import time
from pathlib import Path

import numpy as np
import pandas as pd

HERE = Path(__file__).parent

# Below this, the cell is handed back as UNCERTAIN_CLASS rather than its argmax class. A
# guess at 0.35 and a call at 0.99 are both "the most likely class"; only one of them is
# worth putting on a cell. Overridable per run, and recorded in the saved model so predict
# uses what train chose unless told otherwise.
DEFAULT_MIN_CONFIDENCE = 0.60

# The class a low-confidence cell gets instead. qupath_setup_classes.groovy already creates
# it (yellow), and it is in NON_CELL_CLASSES, so these cells cannot leak back into the
# training corpus as if someone had labelled them.
UNCERTAIN_CLASS = "Uncertain"

# Classes that are not cell types. Never train on them, never predict them.
NON_CELL_CLASSES = {"Clump/debris", "Uncertain", "Training", "Validation", "Nucleus"}


def embedding_columns(df):
    return [c for c in df.columns if c.startswith("e") and c[1:].isdigit()]


def load(path):
    df = pd.read_parquet(path)
    cols = embedding_columns(df)
    if not cols:
        raise SystemExit(f"{path} has no embedding columns -- run embed_cells.py first")
    return df, cols


def labelled_rows(df):
    """The rows carrying a usable cell-type label."""
    if "qupath_class" not in df.columns:
        raise SystemExit("no 'qupath_class' column -- label cells in QuPath and re-export")
    cls = df.qupath_class.astype("string").fillna("").str.strip()
    return df[(cls != "") & (~cls.isin(NON_CELL_CLASSES))]


# ------------------------------------------------------------- estimators ----
# Every entry is (human name, factory, takes_class_weight). The factory is called fresh for
# each fit: an estimator carries state, and reusing one across folds would leak.
def _estimators():
    from sklearn.ensemble import HistGradientBoostingClassifier, RandomForestClassifier
    from sklearn.linear_model import LogisticRegression
    from sklearn.neighbors import KNeighborsClassifier
    from sklearn.neural_network import MLPClassifier
    from sklearn.svm import SVC

    return {
        "logreg": (
            "Logistic regression",
            lambda cw: LogisticRegression(max_iter=2000, class_weight=cw),
            True,
            "Linear on 1024 embedding dimensions. The default: fast, calibrated "
            "probabilities, and hard to overfit with a few hundred labels."),
        "svm": (
            "SVM (RBF)",
            lambda cw: SVC(kernel="rbf", C=10.0, gamma="scale", probability=True,
                           class_weight=cw, random_state=0),
            True,
            "Non-linear boundary. Often the best of these on embeddings, but "
            "probability=True refits internally and is slow above ~2000 cells."),
        "rf": (
            "Random forest",
            lambda cw: RandomForestClassifier(n_estimators=500, min_samples_leaf=1,
                                              class_weight=cw, random_state=0, n_jobs=-1),
            True,
            "Robust, needs no scaling, gives out-of-the-box feature importance. "
            "Probabilities are vote fractions and tend to sit away from 0 and 1."),
        "hgb": (
            "Gradient boosting",
            lambda cw: HistGradientBoostingClassifier(max_iter=300, learning_rate=0.1,
                                                      class_weight=cw, random_state=0),
            True,
            "Usually the strongest tabular model, but 1024 dense dimensions is not "
            "where trees shine, and it is the slowest to fit here."),
        "knn": (
            "k-nearest neighbours",
            lambda cw: KNeighborsClassifier(n_neighbors=5, weights="distance"),
            False,
            "Pure similarity in embedding space, no model at all. A useful floor: "
            "if nothing beats kNN, the embeddings are doing all the work."),
        "mlp": (
            "Neural net (MLP)",
            lambda cw: MLPClassifier(hidden_layer_sizes=(256,), max_iter=800,
                                     early_stopping=True, random_state=0),
            False,
            "One hidden layer. Needs more labels than the others to pay off; "
            "with under ~500 it usually just matches logistic regression."),
    }


BALANCES = {
    "balanced": "class_weight='balanced' -- rare classes count more in the loss",
    "none": "no correction -- the model follows the class frequencies as they are",
    "oversample": "minority classes duplicated until every class matches the largest",
}


def make_estimator(kind, balance):
    """A fresh estimator, plus the balance that will actually be used for it."""
    table = _estimators()
    if kind not in table:
        raise SystemExit(f"unknown estimator {kind!r}; choose from {', '.join(table)}")
    _, factory, takes_cw, _ = table[kind]
    if balance == "balanced" and not takes_cw:
        # Saying "balanced" and silently doing nothing would be the worst of the three.
        return factory(None), "oversample"
    return factory("balanced" if balance == "balanced" else None), balance


def oversample(X, y, seed=0):
    """Duplicate minority-class rows until every class matches the largest.

    Done per training fold, never once over the whole set: oversampling first puts copies
    of the same cell on both sides of the split, and the scores then measure how well the
    model memorises a duplicate.
    """
    rng = np.random.default_rng(seed)
    classes, counts = np.unique(y, return_counts=True)
    biggest = counts.max()
    idx = [np.arange(len(y))]
    for cls, n in zip(classes, counts):
        if n >= biggest:
            continue
        pool = np.flatnonzero(y == cls)
        idx.append(rng.choice(pool, size=biggest - n, replace=True))
    keep = np.concatenate(idx)
    rng.shuffle(keep)
    return X[keep], y[keep]


def cross_validate(kind, balance, X, y, folds, seed=0):
    """Cross-validated probabilities, with scaling and balancing INSIDE each fold.

    The scaler used to be fitted on every labelled cell before cross-validation, which let
    each fold's test cells influence the mean and variance its own features were measured
    against. Small leak, but free to remove.
    """
    from sklearn.model_selection import StratifiedKFold
    from sklearn.preprocessing import StandardScaler

    classes = np.array(sorted(set(y)))
    col_of = {c: i for i, c in enumerate(classes)}
    proba = np.zeros((len(y), len(classes)))
    skf = StratifiedKFold(n_splits=folds, shuffle=True, random_state=seed)
    for train_idx, test_idx in skf.split(X, y):
        Xtr, ytr = X[train_idx], y[train_idx]
        if balance == "oversample":
            Xtr, ytr = oversample(Xtr, ytr, seed)
        scaler = StandardScaler().fit(Xtr)
        est, _ = make_estimator(kind, balance)
        est.fit(scaler.transform(Xtr), ytr)
        p = est.predict_proba(scaler.transform(X[test_idx]))
        # A fold can miss a class entirely; place its columns by name, not by position.
        for j, cls in enumerate(est.classes_):
            proba[test_idx, col_of[cls]] = p[:, j]
    return classes, proba


def decide(classes, proba, min_confidence):
    """The decision rule, in one place so every caller reports the same thing.

    argmax, then a confidence floor. `prediction` is always the most likely class;
    `applied` is what actually goes on the cell, which is UNCERTAIN_CLASS when the top
    probability is below the floor. The margin (top minus runner-up) is reported but does
    not decide anything -- it is there to tell "nothing fits" (both low) apart from "two
    classes fit equally" (both high, margin small).
    """
    order = np.argsort(-proba, axis=1)
    top = order[:, 0]
    prediction = classes[top]
    probability = proba[np.arange(len(proba)), top]
    runner_up = (proba[np.arange(len(proba)), order[:, 1]] if proba.shape[1] > 1
                 else np.zeros(len(proba)))
    applied = np.where(probability >= min_confidence, prediction, UNCERTAIN_CLASS)
    return prediction, probability, probability - runner_up, applied


def rule_text(min_confidence, classes):
    return (f"RULE: the class with the highest probability wins (argmax over "
            f"{len(classes)} classes: {', '.join(classes)}).\n"
            f"      Below {min_confidence:.2f} the cell is set to '{UNCERTAIN_CLASS}' "
            f"instead -- predictions.csv keeps the class it would have been.")


def write_predictions(ids, classes, proba, min_confidence, out_csv, label):
    """predictions.csv, with the full probability vector and both confidence measures."""
    prediction, probability, margin, applied = decide(classes, proba, min_confidence)
    out = pd.DataFrame({
        "id": np.asarray(ids, dtype=str),
        "prediction": prediction,
        "probability": probability.round(4),
        "margin": margin.round(4),
        "applied": applied,
    })
    # One column per class, so a borderline cell can be inspected without re-running.
    for j, cls in enumerate(classes):
        out[f"p_{cls}"] = proba[:, j].round(4)
    out.to_csv(out_csv, index=False)

    n_unc = int((applied == UNCERTAIN_CLASS).sum())
    print(f"\nwrote {out_csv}: {len(out)} {label}")
    print(rule_text(min_confidence, list(classes)))
    print("\npredicted class (before the confidence floor):")
    print(pd.Series(prediction).value_counts().to_string())
    print(f"\nconfidence: median {np.median(probability):.3f}, "
          f"quartiles {np.percentile(probability, 25):.3f}/{np.percentile(probability, 75):.3f}")
    for lo, hi in ((0.0, 0.4), (0.4, 0.6), (0.6, 0.8), (0.8, 1.01)):
        n = int(((probability >= lo) & (probability < hi)).sum())
        if n:
            print(f"  {lo:.1f}-{hi if hi <= 1 else 1.0:.1f}: {n:5d} cell(s)"
                  f"{'   <- set to ' + UNCERTAIN_CLASS if hi <= min_confidence else ''}")
    ambiguous = int(((probability >= min_confidence) & (margin < 0.15)).sum())
    print(f"\n{n_unc} cell(s) below {min_confidence:.2f} -> '{UNCERTAIN_CLASS}'. "
          f"Correcting those first is the quickest way to improve the model.")
    if ambiguous:
        print(f"{ambiguous} confident cell(s) have a runner-up within 0.15 -- two classes fit "
              f"almost equally.\n  Check a few: usually two types that genuinely look alike.")
    return out


# ---------------------------------------------------------------- explore ----
def explore(args):
    import matplotlib
    matplotlib.use("Agg")
    import matplotlib.pyplot as plt
    from sklearn.cluster import KMeans
    from sklearn.preprocessing import StandardScaler

    df, cols = load(args.cells)
    X = StandardScaler().fit_transform(df[cols].to_numpy(dtype=float))
    km = KMeans(n_clusters=args.clusters, n_init=10, random_state=0)
    df["cluster"] = km.fit_predict(X)

    # The montage must show the SAME pixels that were embedded. When the parquet carries a
    # crop path (QuPath cut it from the open slide) read that; only fall back to the zarr,
    # which is one hard-coded slide, when there is nothing else.
    if "crop" in df.columns:
        from PIL import Image
        root = Path(args.crop_root) if args.crop_root else Path(args.cells).parent
        def thumb(i):
            return np.array(Image.open(root / str(df.loc[i, "crop"])).convert("RGB"))
    else:
        import zarr
        z = zarr.open(args.zarr, mode="r")
        half = args.crop // 2
        H, W = z.shape[-2:]
        print(f"no crop paths in {args.cells.name} -- drawing the montage from {args.zarr}")
        def thumb(i):
            x, y = df.loc[i, "x"], df.loc[i, "y"]
            x0 = max(0, min(int(x) - half, W - args.crop))
            y0 = max(0, min(int(y) - half, H - args.crop))
            return np.moveaxis(z[0, :, 0, y0:y0 + args.crop, x0:x0 + args.crop], 0, -1)
    n_show = 8
    fig, axes = plt.subplots(args.clusters, n_show, figsize=(2.0 * n_show, 2.3 * args.clusters))
    summary = []
    for c in range(args.clusters):
        sub = df[df.cluster == c]
        # Show the cells nearest the cluster centre: the most typical members.
        d = np.linalg.norm(X[sub.index] - km.cluster_centers_[c], axis=1)
        pick = sub.index[np.argsort(d)[:n_show]]
        for j in range(n_show):
            ax = axes[c, j] if args.clusters > 1 else axes[j]
            ax.axis("off")
            if j < len(pick):
                ax.imshow(thumb(pick[j]))
        lab = f"cluster {c}\nn={len(sub)}"
        ax0 = axes[c, 0] if args.clusters > 1 else axes[0]
        ax0.set_title(lab, fontsize=9, loc="left")
        row = {"cluster": c, "n": len(sub)}
        for feat in ["equiv_diameter_um", "nc_ratio", "nucleus_circularity", "cyto_r_minus_g", "area_um2"]:
            if feat in df.columns:
                row[feat] = round(float(sub[feat].median()), 3)
        summary.append(row)

    fig.suptitle("Cells nearest each cluster centre -- name these, then label examples in QuPath", fontsize=13)
    plt.tight_layout()
    out_png = HERE / "clusters.png"
    plt.savefig(out_png, dpi=120)
    print(f"wrote {out_png}")
    table = pd.DataFrame(summary)
    print("\nMedian measurements per cluster:")
    print(table.to_string(index=False))
    table.to_csv(HERE / "cluster_summary.csv", index=False)
    # x/y are absent when the crops came from a folder rather than one slide.
    keep = [c for c in ("id", "image", "x", "y", "cluster") if c in df.columns]
    df[keep].to_csv(HERE / "cluster_assignments.csv", index=False)


# -------------------------------------------------------- shared reporting ----
def describe_training_set(labelled):
    counts = labelled.qupath_class.astype(str).value_counts()
    print("labelled cells available:")
    print(counts.to_string())
    imbalance = counts.max() / max(counts.min(), 1)
    print(f"\nclass imbalance: {imbalance:.1f}x between '{counts.index[0]}' ({counts.max()}) "
          f"and '{counts.index[-1]}' ({counts.min()})")
    if imbalance >= 5:
        print("  That is enough to matter. Accuracy will look good while the rare classes are")
        print("  missed; read per-class RECALL below, and compare the balance strategies with")
        print("  the 'compare' mode.")
    # Which slides the labels came from. One slide's staining and focus is not the next
    # one's, so a model fitted on a single slide usually does not transfer -- and that is
    # invisible in the cross-validated scores, which resample the same slide.
    if "image" in labelled.columns and labelled.image.notna().any():
        per_slide = labelled.image.value_counts()
        print(f"\nfrom {len(per_slide)} slide(s):")
        print(per_slide.to_string())
        if len(per_slide) == 1:
            print("  NOTE: one slide only. The scores below say how well this model works on"
                  "\n  THIS slide; expect worse on a new one until you add labels from others.")
    too_few = counts[counts < 5]
    if len(too_few):
        print(f"\nWARNING: {list(too_few.index)} have under 5 examples; their scores are noise.")
    return counts


def fold_count(counts, asked):
    """Stratified CV cannot use more folds than the smallest class has members."""
    return max(0, min(asked, int(counts.min())))


# ---------------------------------------------------------------- compare ----
def compare(args):
    from sklearn.metrics import balanced_accuracy_score, f1_score, recall_score

    df, cols = load(args.cells)
    labelled = labelled_rows(df)
    if len(labelled) < 20:
        raise SystemExit(f"only {len(labelled)} labelled cells -- label ~40-60 per type first")
    counts = describe_training_set(labelled)

    # Comparing is 6 estimators x 3 balances x every fold. On the whole corpus the slow
    # ones (SVM, gradient boosting) turn that into hours, and the ranking barely moves --
    # so compare on a stratified sample by default and say so. Training still uses
    # everything; this cap exists only to make the comparison finishable.
    if args.max_cells and len(labelled) > args.max_cells:
        rng = np.random.default_rng(args.seed)
        share = args.max_cells / len(labelled)
        keep = []
        for cls, group in labelled.groupby(labelled.qupath_class.astype(str)):
            # At least 2 per class, or stratified CV cannot split it.
            n = max(2, min(len(group), int(round(len(group) * share))))
            keep.extend(rng.choice(group.index.to_numpy(), size=n, replace=False))
        labelled = labelled.loc[sorted(keep)]
        counts = labelled.qupath_class.astype(str).value_counts()
        print(f"\ncomparing on a stratified sample of {len(labelled)} cells "
              f"(--max-cells {args.max_cells}); the imbalance is preserved.")
        print("  Pass --max-cells 0 to use every labelled cell -- expect hours with the slow"
              "\n  estimators, or narrow the field with --estimators logreg rf mlp.")

    folds = fold_count(counts, args.folds)
    if folds < 2:
        raise SystemExit(f"the smallest class has {counts.min()} example(s); "
                         f"cross-validation needs at least 2")

    X = labelled[cols].to_numpy(dtype=float)
    y = labelled.qupath_class.astype(str).to_numpy()
    table = _estimators()
    kinds = args.estimators or list(table)
    balances = args.balances or list(BALANCES)

    print(f"\n=== comparing {len(kinds)} estimator(s) x {len(balances)} balance setting(s), "
          f"{folds}-fold cross-validation ===")
    print("Ranked by MACRO RECALL: the unweighted mean of per-class recall, so a model that")
    print("ignores eosinophils is punished however many macrophages it gets right.\n")

    rows = []
    for kind in kinds:
        for balance in balances:
            _, used = make_estimator(kind, balance)
            if used != balance:
                print(f"  ({table[kind][0]} has no class_weight; using '{used}' for 'balanced')")
            t0 = time.time()
            try:
                classes, proba = cross_validate(kind, used, X, y, folds, args.seed)
            except Exception as exc:                      # one bad model must not kill the run
                print(f"  {table[kind][0]:22} {balance:11} FAILED: {exc}")
                continue
            pred = classes[proba.argmax(axis=1)]
            rows.append({
                "estimator": kind,
                "name": table[kind][0],
                "balance": balance,
                "macro_recall": recall_score(y, pred, average="macro", zero_division=0),
                "macro_f1": f1_score(y, pred, average="macro", zero_division=0),
                "balanced_accuracy": balanced_accuracy_score(y, pred),
                "accuracy": float((pred == y).mean()),
                "worst_class_recall": min(
                    recall_score(y, pred, average=None, zero_division=0,
                                 labels=classes).tolist()),
                "seconds": round(time.time() - t0, 1),
            })
            print(f"  {table[kind][0]:22} {balance:11} "
                  f"macro recall {rows[-1]['macro_recall']:.3f}  "
                  f"({rows[-1]['seconds']:.1f}s)")

    if not rows:
        raise SystemExit("every combination failed -- see the messages above")
    res = pd.DataFrame(rows).sort_values("macro_recall", ascending=False).reset_index(drop=True)
    show = res[["name", "balance", "macro_recall", "worst_class_recall", "macro_f1",
                "balanced_accuracy", "accuracy", "seconds"]]
    print("\n" + show.to_string(index=False, float_format=lambda v: f"{v:.3f}"))
    out_csv = HERE / "model_comparison.csv"
    res.to_csv(out_csv, index=False)
    print(f"\nwrote {out_csv}")

    best = res.iloc[0]
    print(f"\nBEST: {best['name']} with balance '{best['balance']}' "
          f"-- macro recall {best['macro_recall']:.3f}, "
          f"worst class {best['worst_class_recall']:.3f}")
    print(f"  Train it with:  --estimator {best['estimator']} --balance {best['balance']}")
    spread = res.macro_recall.max() - res.macro_recall.min()
    if spread < 0.05:
        print(f"  All of them land within {spread:.3f} of each other, so the choice hardly")
        print("  matters here -- more labels will help more than a different model.")
    print("\nThese are cross-validated on the labels you have. With one slide's labels they")
    print("say how well a model does on THAT slide; they cannot tell you how it transfers.")


# ------------------------------------------------------------------ train ----
def train(args):
    from sklearn.metrics import classification_report, confusion_matrix
    from sklearn.preprocessing import StandardScaler

    df, cols = load(args.cells)
    labelled = labelled_rows(df)
    if len(labelled) < 20:
        raise SystemExit(f"only {len(labelled)} labelled cells -- label ~40-60 per type first")

    table = _estimators()
    name, _, takes_cw, blurb = table.get(args.estimator, (args.estimator, None, True, ""))
    counts = describe_training_set(labelled)
    _, used_balance = make_estimator(args.estimator, args.balance)
    print(f"\nestimator: {name} -- {blurb}")
    print(f"balance  : {used_balance} -- {BALANCES[used_balance]}")
    if used_balance != args.balance:
        print(f"           (asked for '{args.balance}', which {name} does not support)")

    X = labelled[cols].to_numpy(dtype=float)
    y = labelled.qupath_class.astype(str).to_numpy()

    # Honest estimate: every prediction comes from a fold that never saw that cell, and the
    # scaler and the oversampling happen inside the fold too.
    folds = fold_count(counts, args.folds)
    if folds >= 2:
        classes, proba = cross_validate(args.estimator, used_balance, X, y, folds, args.seed)
        pred = classes[proba.argmax(axis=1)]
        print(f"\ncross-validated ({folds}-fold) -- per-class recall is what matters:")
        print(classification_report(y, pred, zero_division=0))
        print("confusion matrix (rows = truth, columns = predicted):")
        print(pd.DataFrame(confusion_matrix(y, pred, labels=classes),
                           index=classes, columns=classes).to_string())
        # How trustworthy the probabilities are, measured on cells the model did not see.
        conf = proba.max(axis=1)
        right = pred == y
        print(f"\nconfidence on held-out cells: {conf[right].mean():.3f} when right, "
              f"{conf[~right].mean():.3f} when wrong"
              if (~right).any() else
              f"\nconfidence on held-out cells: {conf.mean():.3f} (nothing wrong to compare)")
        above = conf >= args.min_confidence
        if above.any() and (~above).any():
            print(f"  at the {args.min_confidence:.2f} floor: "
                  f"{int(above.sum())} cell(s) kept, {float(right[above].mean()):.1%} of them "
                  f"correct; {int((~above).sum())} sent to '{UNCERTAIN_CLASS}', "
                  f"{float(right[~above].mean()):.1%} of those would have been correct")
    else:
        print("\ntoo few examples in the smallest class for cross-validation -- skipping scores")

    # The real fit, on everything.
    if used_balance == "oversample":
        Xfit, yfit = oversample(X, y, args.seed)
        print(f"\noversampled {len(X)} labelled cells to {len(Xfit)} for the final fit")
    else:
        Xfit, yfit = X, y
    scaler = StandardScaler().fit(Xfit)
    clf, _ = make_estimator(args.estimator, used_balance)
    clf.fit(scaler.transform(Xfit), yfit)

    # Keep the scaler with the model: predictions must be standardised the same way, and a
    # scaler refitted on different cells would shift every feature.
    import joblib
    # The crop style is part of the measurement, not a detail: a model fitted on crops with
    # the neighbouring cells painted out, applied to crops that still contain them, is being
    # shown a different picture of the same cell. Record it so predict can refuse.
    style = (str(labelled.crop_style.iloc[0]) if "crop_style" in labelled.columns
             and labelled.crop_style.notna().any() else "unknown")
    bundle = {"clf": clf, "scaler": scaler, "columns": cols, "classes": list(clf.classes_),
              "n_training_cells": int(len(labelled)), "crop_style": style,
              # Recorded so predict can report how this model was made, and so the
              # confidence floor chosen at training time carries over to every later run.
              "estimator": args.estimator, "estimator_name": name,
              "balance": used_balance, "min_confidence": float(args.min_confidence),
              "class_counts": {str(k): int(v) for k, v in counts.items()},
              "sklearn_version": __import__("sklearn").__version__}
    joblib.dump(bundle, args.model)
    print(f"\nclassifier saved to {args.model}")

    rest = df[~df.index.isin(labelled.index)]
    if len(rest) == 0:
        print("\nevery cell is labelled; nothing to predict")
        return
    probs = clf.predict_proba(scaler.transform(rest[cols].to_numpy(dtype=float)))
    write_predictions(rest["id"].astype(str).to_numpy(), clf.classes_, probs,
                      args.min_confidence, HERE / "predictions.csv",
                      "predictions for the unlabelled cells")


# ---------------------------------------------------------------- predict ----
def predict(args):
    import joblib
    if not args.model.exists():
        raise SystemExit(f"no classifier at {args.model} -- run 'train' first")
    bundle = joblib.load(args.model)
    df, cols = load(args.cells)
    missing = [c for c in bundle["columns"] if c not in df.columns]
    if missing:
        raise SystemExit(f"{len(missing)} embedding columns missing -- were these cells embedded "
                         f"with the same model?")

    # Said plainly because the export step that runs just before this one used to announce
    # that the labelled cells "become the training set", which they do not here.
    print(f"APPLYING the saved classifier at {args.model}. Nothing is fitted in this mode:")
    print(f"  {bundle.get('estimator_name', 'classifier')}, "
          f"balance '{bundle.get('balance', 'unknown')}', trained on "
          f"{bundle['n_training_cells']} cell(s), crops: {bundle.get('crop_style', 'unknown')}")
    print(f"  classes: {', '.join(bundle['classes'])}")
    if bundle.get("class_counts"):
        print("  it was trained on: " + ", ".join(f"{k} {v}" for k, v in
                                                  bundle["class_counts"].items()))

    trained_style = bundle.get("crop_style", "unknown")
    here_style = (str(df.crop_style.iloc[0]) if "crop_style" in df.columns
                  and df.crop_style.notna().any() else "unknown")
    if trained_style == "unknown":
        # Saved before crops recorded their style -- i.e. cut with the neighbouring cells
        # still in them. It will predict, but on a different kind of picture than it saw.
        print("WARNING: this classifier does not say how its crops were made, so it predates"
              "\n  the neighbour painting. Retrain it ('train on labelled corpus') before"
              "\n  trusting these predictions.")
    if "unknown" not in (trained_style, here_style) and trained_style != here_style:
        raise SystemExit(
            f"crop style mismatch: the classifier was trained on '{trained_style}' crops but "
            f"these are '{here_style}'.\nSet cropStyle in bal_config.groovy to "
            f"'{trained_style}' and re-export, or retrain on '{here_style}' crops.")

    # A hand-set class is ground truth and the only thing here a person spent time on. The
    # import applies predictions by ID, so predicting a labelled cell REPLACES that label
    # with a guess, and afterwards nothing distinguishes the two. Leave them out unless
    # asked. ('train' never had this problem -- it only predicts the unlabelled cells.)
    n_all = len(df)
    if "qupath_class" in df.columns:
        has_label = df.qupath_class.notna() & (df.qupath_class.astype(str).str.strip() != "")
        n_labelled = int(has_label.sum())
        if n_labelled and not args.overwrite:
            df = df[~has_label]
            print(f"\nkeeping the {n_labelled} class(es) you set by hand -- they are NOT "
                  f"retrained on and NOT re-predicted; predicting the other {len(df)} cell(s)")
            print("  (--overwrite, or the dialog's tick box, re-predicts them too)")
        elif n_labelled:
            print(f"\nOVERWRITING the {n_labelled} class(es) set by hand, as asked")
    if df.empty:
        raise SystemExit(f"all {n_all} cells already carry a hand-set class -- nothing to predict")

    X = bundle["scaler"].transform(df[bundle["columns"]].to_numpy(dtype=float))
    probs = bundle["clf"].predict_proba(X)
    # The floor the model was trained with, unless this run names its own.
    floor = (args.min_confidence if args.min_confidence is not None
             else bundle.get("min_confidence", DEFAULT_MIN_CONFIDENCE))
    write_predictions(df["id"].astype(str).to_numpy(), bundle["clf"].classes_, probs,
                      floor, HERE / "predictions.csv", "predictions")


def main():
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest="cmd", required=True)
    for name in ("explore", "compare", "train", "predict"):
        p = sub.add_parser(name)
        p.add_argument("--cells", type=Path, default=HERE / "cells.parquet")
        p.add_argument("--zarr", default=r"C:\Users\Labsfs\Desktop\Mathilde\SFS\bal2.zarr\2\0",
                       help="fallback for the montage when the parquet has no crop paths")
        p.add_argument("--crop", type=int, default=128)
        p.add_argument("--model", type=Path, default=HERE / "classifier.joblib")
        if name == "explore":
            p.add_argument("--clusters", type=int, default=6)
            p.add_argument("--crop-root", dest="crop_root",
                           help="folder the parquet's crop paths are relative to")
        if name in ("compare", "train"):
            p.add_argument("--seed", type=int, default=0)
        if name == "train":
            p.add_argument("--folds", type=int, default=5)
        if name == "compare":
            # Three folds, not five: this is a ranking, not a final score, and it runs
            # 18 combinations of it.
            p.add_argument("--folds", type=int, default=3)
            p.add_argument("--max-cells", dest="max_cells", type=int, default=2000,
                           help="stratified sample to compare on (0 = all of them)")
            p.add_argument("--estimators", nargs="*", choices=list(_estimators()),
                           help="default: all of them")
            p.add_argument("--balances", nargs="*", choices=list(BALANCES),
                           help="default: all of them")
        if name == "train":
            p.add_argument("--estimator", default="logreg", choices=list(_estimators()))
            p.add_argument("--balance", default="balanced", choices=list(BALANCES))
        if name in ("train", "predict"):
            # train writes its value into the model; predict inherits it unless overridden,
            # so the floor a model was judged at is the floor it is used at.
            p.add_argument("--min-confidence", dest="min_confidence", type=float,
                           default=DEFAULT_MIN_CONFIDENCE if name == "train" else None,
                           help=f"below this the cell becomes '{UNCERTAIN_CLASS}' "
                                f"(default {DEFAULT_MIN_CONFIDENCE} / the model's own)")
        if name == "predict":
            # Off by default: predicting a cell you labelled by hand destroys that label.
            p.add_argument("--overwrite", action="store_true",
                           help="also re-predict cells that already carry a hand-set class")
    args = ap.parse_args()
    {"explore": explore, "compare": compare, "train": train, "predict": predict}[args.cmd](args)


if __name__ == "__main__":
    main()
