<#
    One-shot setup for the BAL cell segmentation and classification project.

    WHAT IT DOES
      1. Checks everything it needs and REPORTS before touching anything.
      2. Creates the two conda environments and installs the pinned requirements.
      3. Downloads the QuPath Cellpose extension and puts it where QuPath looks.
      4. Makes the directory junctions that publish the scripts to QuPath.
      5. Writes bal_config.local.groovy with the paths it just found.
      6. Pre-downloads the model weights, so the first real run is not a 4 GB wait.
      7. Runs the project's own test harnesses to prove the install works.

    WHAT IT CANNOT DO, and will tell you about instead:
      - Install QuPath, conda or the NVIDIA driver. Those are separate installers with
        their own licence prompts; guessing at a silent install of someone else's software
        is how you end up with a broken machine and no error message.
      - Create the QuPath project, choose the image series, or set the class list. The class
        list belongs to the QuPath WINDOW, not the project, so it cannot be set headlessly
        without QuPath overwriting it on the next save.
      - Supply the slide data.

    SAFE TO RE-RUN. Anything already in place is detected and left alone. Nothing is
    deleted or overwritten without -Force, and an existing bal_config.local.groovy is
    backed up before being replaced.

    USAGE
      .\install.ps1 -DryRun        # report what it would do, change nothing
      .\install.ps1                # do it
      .\install.ps1 -SkipCpsam     # skip the 1.23 GB Cellpose-SAM weights
      .\install.ps1 -Force         # recreate environments, re-download, replace junctions

    Targets Windows PowerShell 5.1, which is what ships with Windows.
#>

[CmdletBinding()]
param(
    [switch]$DryRun,
    [switch]$Force,
    # cpsam is fetched by DEFAULT. -SkipCpsam opts out; -WithCpsam is kept so older
    # command lines still work, and now does nothing.
    [switch]$SkipCpsam,
    [switch]$WithCpsam,
    [switch]$SkipEnvs,
    [switch]$SkipExtension,
    [switch]$SkipWeights,
    [switch]$SkipConfig,
    [switch]$SkipVerify,
    [switch]$CpuOnly,
    [switch]$Cuda,
    [string]$ExtensionZip,
    [string]$ExtensionZipUrl,
    # Appended to both environment names, so a trial install cannot touch a working one.
    # With -QuPathUserDir and -SkipConfig this gives a fully isolated rehearsal:
    #   .\install.ps1 -EnvSuffix -trial -QuPathUserDir C:\temp\qp-trial -SkipConfig
    [string]$EnvSuffix,
    [string]$CondaExe,
    [string]$QuPathDir,
    [string]$QuPathUserDir
)

$ErrorActionPreference = 'Stop'
# Windows PowerShell 5.1 defaults to TLS 1.0 for Invoke-WebRequest, which GitHub refuses.
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
# Let the system proxy present the logged-in user's credentials. On a hospital or university
# network an authenticating proxy refuses anonymous requests, and Invoke-WebRequest reports
# that as "unable to connect to the remote server" -- which reads like the site being down.
# This is the way to do it: -ProxyUseDefaultCredentials cannot be used without also passing
# -Proxy, so adding that switch to the call makes EVERY request fail with a missing-parameter
# error instead, on every machine, network or not.
try {
    if ([System.Net.WebRequest]::DefaultWebProxy) {
        [System.Net.WebRequest]::DefaultWebProxy.Credentials = [System.Net.CredentialCache]::DefaultNetworkCredentials
    }
} catch { }

# --- everything printed also goes to a file -------------------------------------------
# WHY: when this fails on a machine nobody can look at, "it didn't work" is not something
# anyone can act on. conda and pip write their real errors to stderr, which scrolls past and
# is gone the moment the window closes. The transcript keeps the lot, so the whole report is
# one file to send on.
$LogFile = Join-Path $PSScriptRoot 'install-log.txt'
$script:Transcribing = $false
try {
    Start-Transcript -Path $LogFile -Force | Out-Null
    $script:Transcribing = $true
} catch {
    Write-Host "  (could not start a log at $LogFile -- $($_.Exception.Message))" -ForegroundColor DarkGray
}

# --- pinned, because "latest" is how a working install stops working -------------------
$EXT_VERSION  = '0.12.1'
$EXT_ZIP_URL  = "https://github.com/BIOP/qupath-extension-cellpose/releases/download/v$EXT_VERSION/qupath-extension-cellpose-$EXT_VERSION.zip"
# -ExtensionZipUrl points this at an internal mirror, for a network that cannot reach GitHub.
if ($ExtensionZipUrl) { $EXT_ZIP_URL = $ExtensionZipUrl }
$EXT_JAR      = "qupath-extension-cellpose-$EXT_VERSION.jar"
$EXT_QC       = 'run-cellpose-qc.py'          # ships inside the same zip
# The QC script on its own, for when the extension came from a catalog (which installs the
# jar but not this) -- 15 KB instead of fetching the whole release again.
$EXT_QC_URL   = "https://raw.githubusercontent.com/BIOP/qupath-extension-cellpose/v$EXT_VERSION/QC/run-cellpose-qc.py"
$PY_VERSION   = '3.11'
$ENV_SEG      = 'cellpose_seg'
$ENV_CP3      = 'cellpose3'
if ($EnvSuffix) {
    $ENV_SEG = "$ENV_SEG$EnvSuffix"
    $ENV_CP3 = "$ENV_CP3$EnvSuffix"
}
$PHIKON       = 'owkin/phikon-v2'

$RepoRoot   = $PSScriptRoot
$ScriptsDir = Join-Path $RepoRoot 'Mathilde Data\qupath_scripts'

# --- output helpers --------------------------------------------------------------------
$script:Problems = @()
$script:Todo     = @()

function Say      { param($m) Write-Host $m }
function SayHead  { param($m) Write-Host ''; Write-Host "== $m" -ForegroundColor Cyan }
function SayOk    { param($m) Write-Host "  [ok]   $m" -ForegroundColor Green }
function SaySkip  { param($m) Write-Host "  [--]   $m" -ForegroundColor DarkGray }
function SayDo    { param($m) Write-Host "  [do]   $m" -ForegroundColor Yellow }
function SayWarn  { param($m) Write-Host "  [warn] $m" -ForegroundColor Yellow }
function SayBad   { param($m) Write-Host "  [STOP] $m" -ForegroundColor Red; $script:Problems += $m }
function AddTodo  { param($m) $script:Todo += $m }

function RunNative {
    # Runs an exe, streams its output, and returns the exit code. PowerShell 5.1 has no
    # && so every caller checks the code itself.
    param([string]$Exe, [string[]]$Arguments, [string]$What)
    Say "  > $Exe $($Arguments -join ' ')"
    if ($DryRun) { SayDo "would run: $What"; return 0 }
    # | Out-Host, NOT a bare `& $Exe`. A PowerShell function returns EVERYTHING written to
    # its output stream, so a bare call makes the command's entire stdout part of the return
    # value: $rc came back as [every line conda printed + the exit code], `$rc -ne 0` was
    # true for a perfectly successful `conda create`, MakeEnv returned early, and pip never
    # ran. The result was an environment holding python and nothing else, reported as a
    # failed create with conda's own success message quoted inside the error.
    # Out-Host sends the output to the console (and the transcript) without returning it.
    & $Exe @Arguments | Out-Host
    return $LASTEXITCODE
}

function CaptureNative {
    param([string]$Exe, [string[]]$Arguments)
    $out = & $Exe @Arguments
    return ($out | Out-String).Trim()
}

function RunPy {
    # Python code goes through a TEMP FILE, never `python -c "..."`.
    # WHY: PowerShell mangles quotes when it hands an argument to a native exe. A probe of
    # print("torch", torch.__version__, ...) reached python as print(torch, ... with every
    # double quote stripped, and died with "unterminated string literal". A file has no
    # quoting to get wrong.
    param([string]$Py, [string]$Code)
    $f = Join-Path $env:TEMP ("bal-py-" + [guid]::NewGuid().ToString('N') + ".py")
    Set-Content -Path $f -Value $Code -Encoding UTF8
    try {
        $out = & $Py -I $f
        return @{ Code = $LASTEXITCODE; Text = ($out | Out-String).Trim() }
    } finally {
        Remove-Item $f -Force -ErrorAction SilentlyContinue
    }
}

Say ''
Say '================================================================'
Say ' BAL segmentation / classification -- environment setup'
Say '================================================================'
if ($DryRun) { Write-Host ' DRY RUN: nothing will be changed.' -ForegroundColor Magenta }
if ($EnvSuffix) { Write-Host " ISOLATED: environments are '$ENV_SEG' and '$ENV_CP3'." -ForegroundColor Magenta }

# =======================================================================================
SayHead 'Step 0 of 7: checking what is already here'
# =======================================================================================

# --- the repository itself -------------------------------------------------------------
$ReqSeg = Join-Path $RepoRoot 'requirements-cellpose_seg.txt'
$ReqCp3 = Join-Path $RepoRoot 'requirements-cellpose3.txt'
foreach ($f in @($ReqSeg, $ReqCp3, (Join-Path $ScriptsDir 'bal_config.groovy'))) {
    if (Test-Path $f) { SayOk "found $(Split-Path $f -Leaf)" }
    else { SayBad "missing $f -- run this script from the repository root" }
}

# --- Windows ---------------------------------------------------------------------------
if ([Environment]::OSVersion.Platform -ne 'Win32NT') {
    SayBad 'This installer is Windows-only; the project paths are Windows paths.'
}

# --- conda -----------------------------------------------------------------------------
if (-not $CondaExe) {
    $cmd = Get-Command conda -ErrorAction SilentlyContinue
    if ($cmd) { $CondaExe = $cmd.Source }
}
if (-not $CondaExe) {
    # conda is usually not on PATH unless the user ran conda init.
    $guesses = @(
        "$env:LOCALAPPDATA\miniconda3\Scripts\conda.exe",
        "$env:LOCALAPPDATA\anaconda3\Scripts\conda.exe",
        "$env:USERPROFILE\miniconda3\Scripts\conda.exe",
        "$env:USERPROFILE\anaconda3\Scripts\conda.exe",
        "$env:USERPROFILE\miniforge3\Scripts\conda.exe",
        "C:\ProgramData\miniconda3\Scripts\conda.exe",
        "C:\ProgramData\anaconda3\Scripts\conda.exe"
    )
    $CondaExe = $guesses | Where-Object { Test-Path $_ } | Select-Object -First 1
}
if ($CondaExe) {
    $cv = CaptureNative $CondaExe @('--version')
    SayOk "conda: $cv  ($CondaExe)"
} else {
    SayBad 'No conda found. Install Miniconda (https://www.anaconda.com/download/success), then re-run. Pass -CondaExe <path> if it is somewhere unusual.'
}

# --- GPU -------------------------------------------------------------------------------
# A missing GPU is NOT a reason to stop. It only decides which PyTorch build to install.
$HasNvidiaGpu = $false
$smi = Get-Command nvidia-smi -ErrorAction SilentlyContinue
if ($smi) {
    $gpu = CaptureNative $smi.Source @('--query-gpu=name,memory.total,driver_version', '--format=csv,noheader')
    if ($LASTEXITCODE -eq 0 -and $gpu) {
        $HasNvidiaGpu = $true
        SayOk "GPU: $gpu"
    } else {
        SayWarn "nvidia-smi is installed but reported nothing usable. Treating this as a machine without a GPU."
    }
} else {
    SayOk 'No NVIDIA GPU found -- that is fine, see below.'
}

# -Cuda and -CpuOnly override the detection, for a machine whose driver is not installed yet
# or one where nvidia-smi lies.
if ($Cuda -and $CpuOnly) { SayBad 'Pass -Cuda or -CpuOnly, not both.' }
if ($Cuda)        { $UseCuda = $true }
elseif ($CpuOnly) { $UseCuda = $false }
else              { $UseCuda = $HasNvidiaGpu }

if ($UseCuda) {
    SayOk 'Installing the CUDA build of PyTorch (torch 2.14.0+cu126).'
    if (-not $HasNvidiaGpu) { SayWarn '-Cuda was passed but no GPU was detected; PyTorch will fall back to the CPU until a driver is installed.' }
} else {
    # Measured on the development machine, cyto3 on a 1024 px tile: 0.62 s on an RTX A2000
    # against 4.43 s on CPU. Seven times slower is slow, not unusable -- and that machine's
    # real slide data takes ~3 s a tile on the GPU, so expect ~20 s a tile on CPU.
    if ($HasNvidiaGpu) { SayWarn '-CpuOnly was passed, so the CPU build of PyTorch will be installed even though a GPU is present.' }
    else { SayWarn 'No GPU, so the CPU build of PyTorch will be installed instead. EVERYTHING STILL WORKS.' }
    SayWarn 'Measured: cyto3 segmentation is about 7x slower on CPU (4.4 s against 0.6 s per'
    SayWarn '1024 px tile). A region you draw by hand still finishes in seconds to a minute,'
    SayWarn 'which is the interactive workflow. A WHOLE SLIDE goes from about 2.4 hours to most'
    SayWarn 'of a day, so use qupath_batch_slides.groovy overnight rather than waiting on it.'
    SayWarn 'Not measured on CPU: cpsam (a 304M transformer, expect far worse than 7x) and the'
    SayWarn 'Phikon-v2 classifier. Prefer cyto3 on a CPU machine.'
    SayWarn 'This also saves ~2.5 GB: the CUDA build ships libraries a CPU machine cannot use.'
    AddTodo 'Running on CPU. If this machine does have an NVIDIA GPU, install the driver and re-run with -Force -Cuda; PyTorch brings its own CUDA runtime, so you need the driver only, not a CUDA toolkit.'
}

# --- QuPath ----------------------------------------------------------------------------
if (-not $QuPathDir) {
    $QuPathDir = @(
        "$env:LOCALAPPDATA\QuPath-0.7.0",
        "$env:ProgramFiles\QuPath-0.7.0",
        "$env:LOCALAPPDATA\QuPath-0.7",
        "$env:ProgramFiles\QuPath"
    ) | Where-Object { Test-Path $_ } | Select-Object -First 1
}
$QuPathConsole = $null
if ($QuPathDir) {
    $QuPathConsole = Get-ChildItem -Path $QuPathDir -Filter '*console*.exe' -ErrorAction SilentlyContinue |
                     Select-Object -First 1 -ExpandProperty FullName
    if ($QuPathConsole) { SayOk "QuPath: $QuPathDir" }
    else { SayWarn "QuPath found at $QuPathDir but no console executable in it; the verification step will be skipped." }
} else {
    SayBad 'QuPath 0.7.0 not found. Install it from https://qupath.github.io (version 0.7.0 -- the scripts are pinned to its API), then re-run. Pass -QuPathDir <path> if it is somewhere unusual.'
}

# --- QuPath user directory -------------------------------------------------------------
if (-not $QuPathUserDir) { $QuPathUserDir = Join-Path $env:USERPROFILE 'QuPath\v0.7' }
$ExtDir = Join-Path $QuPathUserDir 'extensions'
if (Test-Path $QuPathUserDir) { SayOk "QuPath user directory: $QuPathUserDir" }
else { SayWarn "QuPath user directory $QuPathUserDir does not exist yet; it will be created. If QuPath is configured to use a different one (Edit > Preferences > QuPath user directory), pass -QuPathUserDir <path> or the extension will land in the wrong place." }

# --- disk --------------------------------------------------------------------------------
# Measured on the development machine: 5.5 GB cellpose_seg + 4.9 GB cellpose3 + 3.6 GB of
# model weights. 16 GB is that plus headroom for pip's temporary files.
$drive = (Get-Item $env:USERPROFILE).PSDrive.Name
$free  = [math]::Round((Get-PSDrive $drive).Free / 1GB, 1)
if ($free -lt 16) { SayWarn "only $free GB free on ${drive}: -- this needs about 14 GB (two environments at ~5 GB each plus 3.6 GB of weights)" }
else { SayOk "disk: $free GB free on ${drive}:" }

if ($script:Problems.Count -gt 0) {
    Say ''
    Write-Host '================================================================' -ForegroundColor Red
    Write-Host " Stopping. Nothing was changed. Fix these first:" -ForegroundColor Red
    foreach ($p in $script:Problems) { Write-Host "   - $p" -ForegroundColor Red }
    Write-Host '================================================================' -ForegroundColor Red
    Say ''
    Say "Full output of this run: $LogFile"
    if ($script:Transcribing) { try { Stop-Transcript | Out-Null } catch { } }
    exit 1
}

# =======================================================================================
SayHead "Step 1 of 7: conda environments"
# =======================================================================================
# WHY TWO: cellpose 3 and cellpose 4 are different packages with the same name and cannot
# coexist. cpsam is a cellpose-4 model; cyto2/cyto3/nuclei are cellpose-3 models.

function WriteGroovy {
    # Writes a Groovy file as UTF-8 with NO byte-order mark.
    #
    # WHY THIS IS NOT Set-Content -Encoding UTF8: in Windows PowerShell 5.1 that writes a
    # BOM, and Groovy will not parse one. bal_config.local.groovy came out starting EF BB BF
    # and died with "Unexpected character: '?' @ line 1, column 1" -- whereupon
    # bal_config.groovy swallows the error by design (a broken local file must never stop the
    # pipeline) and silently falls back to its own defaults. On the machine the defaults were
    # written for that is invisible. On any other machine every path is then wrong, and the
    # first thing the user sees is "No cellpose_seg environment found for this Windows user".
    #
    # UTF8Encoding($false) rather than ASCII, because a Windows user name can contain
    # non-ASCII characters and those must survive into the paths.
    param([string]$Path, [string]$Text)
    [System.IO.File]::WriteAllText($Path, $Text, (New-Object System.Text.UTF8Encoding($false)))
}

function FetchFile {
    # Downloads a URL, trying more than one transport.
    #
    # WHY: Invoke-WebRequest in Windows PowerShell 5.1 does not present credentials to an
    # authenticating proxy unless told to, and on a hospital or university network that comes
    # back as "unable to connect to the remote server" -- which sounds like the site is down
    # when in fact the proxy refused an anonymous request. curl.exe ships with Windows 10+,
    # goes through WinHTTP/schannel, and frequently succeeds where IWR fails, so it is tried
    # second. GitHub releases also redirect to objects.githubusercontent.com, which some
    # filters block separately from github.com.
    #
    # Returns $true on success. NEVER throws: a failed download must not kill the run.
    param([string]$Url, [string]$OutFile)

    try {
        Say "  . Invoke-WebRequest $Url"
        Invoke-WebRequest -Uri $Url -OutFile $OutFile -UseBasicParsing -ErrorAction Stop
        if ((Test-Path $OutFile) -and ((Get-Item $OutFile).Length -gt 0)) { return $true }
    } catch {
        SayWarn "Invoke-WebRequest failed: $($_.Exception.Message)"
    }

    $curl = Get-Command curl.exe -ErrorAction SilentlyContinue
    if ($curl) {
        try {
            Say "  . curl.exe -L $Url"
            # -f so an HTTP error is a non-zero exit rather than a saved error page.
            & $curl.Source '-fLsS' '-o' $OutFile $Url
            if ($LASTEXITCODE -eq 0 -and (Test-Path $OutFile) -and ((Get-Item $OutFile).Length -gt 0)) { return $true }
            SayWarn "curl.exe exited $LASTEXITCODE"
        } catch {
            SayWarn "curl.exe failed: $($_.Exception.Message)"
        }
    }
    return $false
}

function ResolveReq {
    # Which requirements file to actually install from.
    #
    # The files pin torch 2.14.0+cu126, which is correct on a GPU machine and 2.5 GB of dead
    # weight without one -- CUDA libraries that can never load. On a CPU machine the two
    # torch lines and the index URL are rewritten to the CPU build, which exists at the same
    # versions (torch-2.14.0+cpu and torchvision-0.29.0+cpu, both checked on the index).
    # A temp copy, so the committed files stay the GPU truth and nothing is edited in place.
    param([string]$ReqFile)
    if ($UseCuda) { return $ReqFile }
    $tmp = Join-Path $env:TEMP ('bal-cpu-' + (Split-Path $ReqFile -Leaf))
    $rewritten = (Get-Content $ReqFile) -replace '\+cu126', '+cpu' -replace 'whl/cu126', 'whl/cpu'
    Set-Content -Path $tmp -Value $rewritten -Encoding ASCII
    SaySkip "using a CPU-only copy of $(Split-Path $ReqFile -Leaf)"
    return $tmp
}

function TosHint {
    # The commonest reason conda create fails on a FRESH Miniconda in 2026: conda 26 gates
    # Anaconda's own channels behind their Terms of Service, and refuses to install from a
    # channel whose ToS has not been accepted. An established machine has already accepted
    # it, which is exactly why this never shows up where the installer was developed.
    #
    # This installer will NOT accept it for you. It is Anaconda's licence agreement, it has
    # commercial-use conditions, and agreeing to it is the account holder's decision.
    $accepted = @(
        (Join-Path $env:USERPROFILE '.conda\tos'),
        (Join-Path $env:USERPROFILE '.config\conda\tos'),
        'C:\ProgramData\conda\tos'
    ) | Where-Object { (Test-Path $_) -and (@(Get-ChildItem $_ -ErrorAction SilentlyContinue).Count -gt 0) }

    Say ''
    if ($accepted.Count -gt 0) {
        SayWarn "A channel Terms of Service has been accepted on this machine ($($accepted[0])), so that is probably NOT the cause."
    } else {
        SayWarn 'LIKELY CAUSE: no Anaconda Terms of Service acceptance was found on this machine.'
        SayWarn 'conda 26 refuses to install from a channel whose ToS has not been accepted, and a'
        SayWarn 'fresh Miniconda has not. Read it, then accept or reject it yourself:'
        Say ''
        Say "      `"$CondaExe`" tos view"
        Say "      `"$CondaExe`" tos accept"
        Say ''
        SayWarn 'This installer deliberately does not accept it for you -- it is Anaconda''s licence,'
        SayWarn 'with commercial-use conditions, and that is your call, not a script''s.'
        SayWarn 'The alternative is to use Miniforge instead of Miniconda: it defaults to conda-forge,'
        SayWarn 'which has no such gate, and nothing in this project needs Anaconda''s channels.'
    }
    AddTodo 'conda could not create an environment -- see the Terms of Service note above, and install-log.txt.'
}

function EnvExists {
    param([string]$Name)
    $list = CaptureNative $CondaExe @('env', 'list')
    foreach ($line in ($list -split "`n")) {
        $first = ($line.Trim() -split '\s+')[0]
        if ($first -eq $Name) { return $true }
    }
    return $false
}

function EnvPython {
    param([string]$Name)
    $p = CaptureNative $CondaExe @('run', '-n', $Name, 'python', '-c', 'import sys; print(sys.executable)')
    if ($LASTEXITCODE -ne 0) { return $null }
    # conda run can prepend its own chatter; the path is the last non-empty line.
    $lines = @($p -split "`n" | Where-Object { $_.Trim() -ne '' })
    if ($lines.Count -eq 0) { return $null }
    return $lines[-1].Trim()
}

function MakeEnv {
    param([string]$Name, [string]$ReqFile)
    $exists = EnvExists $Name
    if ($exists -and $Force) {
        SayDo "removing existing '$Name' (-Force)"
        $rc = RunNative $CondaExe @('env', 'remove', '-n', $Name, '-y') "remove env $Name"
        if ($rc -ne 0) { SayWarn "could not remove '$Name' (exit $rc); continuing with the existing one" }
        else { $exists = $false }
    }
    if ($exists) {
        SaySkip "'$Name' already exists -- keeping it, and making sure the pins match"
    } else {
        SayDo "creating '$Name' with python $PY_VERSION"
        $rc = RunNative $CondaExe @('create', '-n', $Name, "python=$PY_VERSION", '-y') "conda create $Name"
        if ($rc -ne 0) {
            SayBad "conda create failed for '$Name' (exit $rc) -- conda's own error is above, and in $LogFile"
            TosHint
            return
        }
    }
    SayDo "installing $(Split-Path $ReqFile -Leaf) into '$Name'"
    # The requirements file carries its own --extra-index-url for the torch wheels.
    $actualReq = ResolveReq $ReqFile
    $rc = RunNative $CondaExe @('run', '-n', $Name, '--no-capture-output', 'python', '-m', 'pip', 'install', '-r', $actualReq) "pip install into $Name"
    if ($rc -ne 0) {
        SayBad "pip install failed for '$Name' (exit $rc) -- pip's own error is above, and in $LogFile"
        SayWarn 'If it says "No matching distribution found for torch==2.14.0+cu126": that wheel exists only on'
        SayWarn 'the PyTorch index, and only for CPython 3.11 on 64-bit Windows. Check the environment really is'
        SayWarn 'python 3.11 (conda run -n ' + $Name + ' python -V), and that the --extra-index-url line survived'
        SayWarn 'at the top of the requirements file.'
        return
    }
    # Do not trust the exit code alone. The bug this guards against reported a SUCCESSFUL
    # conda create as a failure and skipped pip entirely, leaving an environment with python
    # and nothing else -- and nothing noticed until two steps later. Importing the one
    # package that matters is a second, independent answer.
    if ($DryRun) { return }
    $py = EnvPython $Name
    if (-not $py) { SayBad "'$Name' has no usable python after install"; return }
    $r = RunPy $py "import cellpose`nprint('cellpose', cellpose.version)"
    if ($r.Code -eq 0) { SayOk "'$Name' works -- $($r.Text)" }
    else {
        SayBad "'$Name' was built but cellpose does not import in it"
        foreach ($l in (@($r.Text -split "`r?`n") | Select-Object -Last 4)) { Say "         $l" }
    }
}

if ($SkipEnvs) {
    SaySkip 'skipped (-SkipEnvs)'
} else {
    MakeEnv $ENV_SEG $ReqSeg
    MakeEnv $ENV_CP3 $ReqCp3
}

# Resolve the interpreters, which the config file needs either way.
$PySeg = $null
$PyCp3 = $null
if (-not $DryRun) {
    if (EnvExists $ENV_SEG) { $PySeg = EnvPython $ENV_SEG }
    if (EnvExists $ENV_CP3) { $PyCp3 = EnvPython $ENV_CP3 }
} else {
    if (EnvExists $ENV_SEG) { $PySeg = EnvPython $ENV_SEG }
    if (EnvExists $ENV_CP3) { $PyCp3 = EnvPython $ENV_CP3 }
}
if ($PySeg) { SayOk "cellpose_seg python: $PySeg" } else { SayWarn 'could not resolve the cellpose_seg interpreter' }
if ($PyCp3) { SayOk "cellpose3 python:    $PyCp3" } else { SayWarn 'could not resolve the cellpose3 interpreter' }

# cellpose 4 runs Cellpose-SAM in bfloat16 on any GPU, and its command line cannot turn that
# off. A GPU older than Ampere (compute < 8.0) has no bfloat16 matrix multiply, so every tile
# fails and QuPath reports 0 cells. The patch makes those GPUs use float32; it changes nothing
# on newer GPUs or the CPU, and a fresh pip install undoes it -- hence running it every time.
$PatchBf16 = Join-Path $RepoRoot 'patch_cellpose_bf16.py'
if ($DryRun) {
    SayDo 'would patch cellpose so older GPUs run Cellpose-SAM in float32'
} elseif ($PySeg -and (Test-Path $PySeg) -and (Test-Path $PatchBf16)) {
    $out = & $PySeg -I $PatchBf16
    if ($LASTEXITCODE -eq 0) { SayOk "bfloat16 fallback: $(($out | Out-String).Trim())" }
    else { SayWarn "bfloat16 fallback not applied: $(($out | Out-String).Trim())"
           AddTodo 'Cellpose-SAM may fail on a GPU older than Ampere (CUBLAS_STATUS_NOT_SUPPORTED, then 0 cells). See patch_cellpose_bf16.py.' }
}

# =======================================================================================
SayHead 'Step 2 of 7: what PyTorch actually ended up with'
# =======================================================================================
# On a GPU machine this catches the commonest silent failure: everything installs and
# nothing uses the GPU. On a CPU machine a False here is the expected answer, not a fault.
foreach ($pair in @(@($ENV_SEG, $PySeg), @($ENV_CP3, $PyCp3))) {
    $name = $pair[0]; $py = $pair[1]
    if (-not $py) { SaySkip "$name -- no interpreter to test"; continue }
    if (-not (Test-Path $py)) { SaySkip "$name -- interpreter not on disk yet"; continue }
    $probe = @'
import torch
ok = torch.cuda.is_available()
name = torch.cuda.get_device_name(0) if ok else ""
print("torch", torch.__version__, "cuda", torch.version.cuda, "available", ok, name)
'@
    $r = RunPy $py $probe
    $txt = $r.Text
    if ($txt -match 'available True') {
        SayOk "$name -- $txt"
    } elseif (-not $UseCuda) {
        # Expected: the CPU build was installed on purpose. Not a fault, and not a to-do.
        SayOk "$name -- CPU build, as chosen. $txt"
    } else {
        SayWarn "$name -- $txt"
        AddTodo "The CUDA build is installed in '$name' but no GPU is visible to it. Install or update the NVIDIA driver -- reinstalling PyTorch will not help, the CUDA runtime is already inside the wheel. It still runs on the CPU meanwhile, about 7x slower for cyto3."
    }
}

# =======================================================================================
SayHead 'Step 3 of 7: the QuPath Cellpose extension'
# =======================================================================================
$jarPath = Join-Path $ExtDir $EXT_JAR
$qcPath  = Join-Path $ExtDir $EXT_QC

# Is the extension ALREADY installed, by any route? QuPath 0.7 can install extensions from a
# catalog, which puts the jar at
#   extensions\catalogs\<catalog>\<extension name>\v<version>\main-jar\qupath-extension-cellpose-<v>.jar
# instead of loose in extensions\. A catalog install is a perfectly good install, and looking
# only for the loose jar made the installer re-download the one thing it needs the internet
# for -- on a machine that already had it.
$existingJar = $null
if (Test-Path $ExtDir) {
    $existingJar = Get-ChildItem -Path $ExtDir -Filter 'qupath-extension-cellpose-*.jar' -Recurse -ErrorAction SilentlyContinue |
                   Where-Object { $_.Name -notmatch 'javadoc|sources' } |
                   Select-Object -First 1
}

if ($SkipExtension) {
    SaySkip 'skipped (-SkipExtension)'
} elseif ($existingJar -and (-not $Force)) {
    SayOk "Cellpose extension already installed: $($existingJar.Name)"
    SaySkip "  at $($existingJar.DirectoryName)"
    if ($existingJar.Name -notmatch [regex]::Escape($EXT_VERSION)) {
        SayWarn "That is not version $EXT_VERSION, which is what this project is pinned to and tested against. It will probably work; if segmentation behaves oddly, install $EXT_VERSION."
    }
    # A catalog install brings the jar but not the QC script, which lives loose in
    # extensions\. Optional: without it, training still runs and QuPath reports that the QC
    # step was skipped. So fetch it quietly and never make it a problem.
    if (Test-Path $qcPath) {
        SaySkip "  run-cellpose-qc.py already present"
    } elseif ($DryRun) {
        SayDo "would fetch run-cellpose-qc.py (15 KB, optional -- training QC only)"
    } else {
        SayDo 'fetching run-cellpose-qc.py (optional, for training quality control)'
        if (FetchFile $EXT_QC_URL $qcPath) {
            SayOk "installed run-cellpose-qc.py ($([math]::Round((Get-Item $qcPath).Length/1KB)) KB)"
        } else {
            Remove-Item $qcPath -Force -ErrorAction SilentlyContinue
            SayWarn 'Could not fetch run-cellpose-qc.py. This is OPTIONAL -- training still works,'
            SayWarn 'QuPath just reports that the quality-control step was skipped. To add it later,'
            SayWarn "download $EXT_QC_URL into $ExtDir"
        }
    }
} else {
    # A zip already on disk wins: either passed with -ExtensionZip, or just dropped next to
    # this script. That is the whole workaround for a network that blocks the download.
    $localZip = $null
    if ($ExtensionZip) {
        if (Test-Path $ExtensionZip) { $localZip = (Resolve-Path $ExtensionZip).Path }
        else { SayWarn "-ExtensionZip $ExtensionZip does not exist; will try to download instead" }
    }
    if (-not $localZip) {
        $beside = Join-Path $PSScriptRoot "qupath-extension-cellpose-$EXT_VERSION.zip"
        if (Test-Path $beside) {
            $localZip = $beside
            SayOk "using the zip found beside this script: $beside"
        }
    }

    if ($DryRun) {
        if ($localZip) { SayDo "would install the extension from $localZip" }
        else { SayDo "would download $EXT_ZIP_URL" }
    } else {
        if (-not (Test-Path $ExtDir)) { New-Item -ItemType Directory -Path $ExtDir -Force | Out-Null }
        $tmp = Join-Path $env:TEMP ("bal-ext-" + [guid]::NewGuid().ToString('N'))
        New-Item -ItemType Directory -Path $tmp -Force | Out-Null
        try {
            $zip = $localZip
            if (-not $zip) {
                SayDo "downloading qupath-extension-cellpose-$EXT_VERSION.zip"
                $zip = Join-Path $tmp 'ext.zip'
                if (-not (FetchFile $EXT_ZIP_URL $zip)) { $zip = $null }
            }
            if (-not $zip) {
                # Report and carry on. The rest of the install is independent of this, and
                # stopping here used to kill the whole run over one file.
                SayWarn 'Could not download the Cellpose extension. Everything else below still ran.'
                Say ''
                Say '    DO THIS: on any machine with web access, download'
                Say "      $EXT_ZIP_URL"
                Say '    then either drop that .zip next to install.ps1 and re-run, or:'
                Say "      .\install.ps1 -ExtensionZip C:\path\to\qupath-extension-cellpose-$EXT_VERSION.zip"
                Say ''
                Say '    Or unzip it yourself and copy both files into:'
                Say "      $ExtDir"
                Say ''
                SayWarn 'If this machine is behind a proxy, set it for this session first:'
                Say '      $env:HTTPS_PROXY = "http://proxy.example:8080"'
                SayWarn 'A GitHub release redirects to objects.githubusercontent.com, which some'
                SayWarn 'filters block separately from github.com -- worth checking with your IT.'
                AddTodo 'The Cellpose extension is NOT installed. QuPath will have no Cellpose menu and no segmentation until it is -- see the instructions above.'
            } else {
                Expand-Archive -Path $zip -DestinationPath $tmp -Force
                # The zip holds the jar and run-cellpose-qc.py. The QC script is optional --
                # without it training still works and QuPath just reports QC was skipped --
                # but it ships here, so there is no reason not to install it.
                foreach ($leaf in @($EXT_JAR, $EXT_QC)) {
                    $src = Get-ChildItem -Path $tmp -Filter $leaf -Recurse | Select-Object -First 1
                    if ($src) {
                        Copy-Item $src.FullName (Join-Path $ExtDir $leaf) -Force
                        SayOk "installed $leaf ($([math]::Round($src.Length/1KB)) KB)"
                    } else {
                        SayWarn "$leaf was not in the zip -- the release layout may have changed"
                    }
                }
                AddTodo 'Restart QuPath -- extensions are only loaded at startup.'
            }
        } catch {
            SayWarn "Installing the extension failed: $($_.Exception.Message)"
            AddTodo 'The Cellpose extension may not be installed -- check the Extensions menu in QuPath, and see install-log.txt.'
        } finally {
            Remove-Item $tmp -Recurse -Force -ErrorAction SilentlyContinue
        }
    }
}

# =======================================================================================
SayHead 'Step 4 of 7: publish the scripts to QuPath (directory junctions)'
# =======================================================================================
# Mathilde Data\qupath_scripts is the single copy. Junctions mean editing a file there
# changes what QuPath runs, with no copy step to forget. NEVER hard links: editing replaces
# the inode, the menu copy goes stale, and QuPath silently runs old code.

function MakeJunction {
    param([string]$Link, [string]$Target, [string]$Why)
    if (Test-Path $Link) {
        $item = Get-Item $Link -Force
        $existing = $null
        if ($item.PSObject.Properties.Name -contains 'Target') { $existing = @($item.Target)[0] }
        if ($existing -and ((Resolve-Path $existing -ErrorAction SilentlyContinue).Path -eq (Resolve-Path $Target).Path)) {
            SaySkip "$Link -> already correct"
            return
        }
        if (-not $Force) {
            # Fail safe: a real folder here may hold someone's scripts.
            SayWarn "$Link exists and is not a junction to $Target. Left alone. Move it aside, or re-run with -Force."
            AddTodo "Deal with $Link by hand, then re-run -- without it, $Why"
            return
        }
        SayDo "removing $Link (-Force)"
        if (-not $DryRun) { Remove-Item $Link -Recurse -Force }
    }
    SayDo "linking $Link -> $Target"
    if (-not $DryRun) {
        $parent = Split-Path $Link -Parent
        if (-not (Test-Path $parent)) { New-Item -ItemType Directory -Path $parent -Force | Out-Null }
        New-Item -ItemType Junction -Path $Link -Target $Target | Out-Null
        SayOk "linked ($Why)"
    }
}

MakeJunction (Join-Path $QuPathUserDir 'scripts') $ScriptsDir 'the scripts will not appear under Automate > User scripts'
$projDir = Join-Path $RepoRoot 'QuPath Project'
if (Test-Path $projDir) {
    MakeJunction (Join-Path $projDir 'scripts') $ScriptsDir "the project's own scripts folder will be missing"
} else {
    SaySkip "no 'QuPath Project' folder yet -- skipping its scripts junction"
    AddTodo "After creating the QuPath project, re-run this installer (or just .\install.ps1 -SkipEnvs -SkipExtension -SkipWeights) to add the project's scripts junction."
}

# =======================================================================================
SayHead 'Step 5 of 7: bal_config.local.groovy'
# =======================================================================================
# Every machine-specific path in one git-ignored file that overrides bal_config.groovy.
# Only the keys present here are overridden.
$localCfg = Join-Path $ScriptsDir 'bal_config.local.groovy'

# Groovy wants forward slashes. Computed up front as plain variables, because building the
# lines with string + concatenation inside an @(...) array literal does NOT concatenate:
# PowerShell parses 'a' + (expr) + 'b' there as THREE array elements, which silently wrote a
# config file with each path on its own broken line.
function ToFwd { param([string]$p) if ($p) { return ($p -replace '\\', '/') } else { return '' } }
$fSeg   = ToFwd $PySeg
$fCp3   = ToFwd $PyCp3
$fRoot  = ToFwd $RepoRoot
$fClsfy = ToFwd (Join-Path $RepoRoot 'Mathilde Data\bal_classify')
$fGt    = ToFwd (Join-Path $RepoRoot 'Mathilde Data\cellpose_ground_truth')
$stamp  = Get-Date -Format 'yyyy-MM-dd HH:mm'

# A here-string with interpolation: no concatenation to misparse, and the quotes survive
# because nothing hands this to a native exe.
$cfgText = @"
// Written by install.ps1 on $stamp.
// Machine-specific paths. This file is git-ignored and overrides bal_config.groovy;
// only the keys below are replaced. Edit it freely -- re-running the installer backs
// up your copy before writing a new one.
[
    // Lists: the first path that EXISTS wins, so a shared machine can hold several.
    pythonCellpose4 : ["$fSeg"],
    pythonCellpose3 : ["$fCp3"],

    projectRoot     : "$fRoot",
    balClassifyDir  : "$fClsfy",
    groundTruthDir  : "$fGt",
]
"@

if ($SkipConfig) {
    SaySkip 'skipped (-SkipConfig) -- keeping whatever bal_config.local.groovy says now'
} elseif (-not $PySeg -or -not $PyCp3) {
    SayWarn 'not writing the config: one of the interpreters could not be resolved. Fix step 1 and re-run, or write bal_config.local.groovy by hand (INSTALL.md section 6).'
} elseif ($DryRun) {
    SayDo "would write $localCfg"
    Say ''
    # Previewed from the exact text that would be written, line by line.
    foreach ($l in ($cfgText -split "`r?`n")) { Say "         $l" }
} else {
    if (Test-Path $localCfg) {
        $existing = Get-Content $localCfg -Raw
        # Compare without the timestamp line, or every run looks like a change.
        $stripA = ($existing  -split "`r?`n" | Where-Object { $_ -notmatch '^// Written by install\.ps1' }) -join "`n"
        $stripB = ($cfgText   -split "`r?`n" | Where-Object { $_ -notmatch '^// Written by install\.ps1' }) -join "`n"
        if ($stripA.Trim() -eq $stripB.Trim()) {
            SaySkip 'bal_config.local.groovy already says exactly this'
        } else {
            $backup = "$localCfg.bak-" + (Get-Date -Format 'yyyyMMdd-HHmmss')
            Copy-Item $localCfg $backup
            SayWarn "existing config backed up to $(Split-Path $backup -Leaf)"
            WriteGroovy $localCfg $cfgText
            SayOk 'wrote bal_config.local.groovy'
        }
    } else {
        WriteGroovy $localCfg $cfgText
        SayOk 'wrote bal_config.local.groovy'
    }

    # Prove QuPath can actually READ it. bal_config.groovy deliberately swallows a broken
    # local file so a typo cannot stop the pipeline -- which also means a file it cannot
    # parse leaves no error anywhere except one line in the log, and every path silently
    # reverts to the built-in defaults. Writing the file is not the same as it working.
    if ($QuPathConsole -and -not $SkipVerify) {
        $probe = Join-Path $env:TEMP ('bal-cfgcheck-' + [guid]::NewGuid().ToString('N') + '.groovy')
        $cfgPathFwd = ToFwd (Join-Path $ScriptsDir 'bal_config.groovy')
        $expect = ToFwd $PySeg
        WriteGroovy $probe "def CFG = evaluate(new File(`"$cfgPathFwd`"))`nprintln 'CHECK_PY=' + CFG.pythonCellpose4[0]"
        try {
            $out = & $QuPathConsole script $probe
            $txt = ($out | Out-String)
            if ($txt -match 'ignoring bal_config\.local\.groovy') {
                SayBad 'QuPath could not parse the config that was just written -- it is being ignored, and every path has silently reverted to the defaults in bal_config.groovy.'
                foreach ($l in (@($txt -split "`r?`n" | Where-Object { $_ -match 'ignoring|Unexpected|error' }) | Select-Object -First 3)) { Say "         $l.Trim()" }
            } elseif ($txt -match [regex]::Escape("CHECK_PY=$expect")) {
                SayOk 'QuPath reads it and the python path comes back correct'
            } else {
                SayWarn 'QuPath read the config but did not return the expected python path. Check it by hand.'
            }
        } catch {
            SayWarn "could not verify the config through QuPath: $($_.Exception.Message)"
        } finally {
            Remove-Item $probe -Force -ErrorAction SilentlyContinue
        }
    }
}

# =======================================================================================
SayHead 'Step 6 of 7: model weights'
# =======================================================================================
# Not required now -- they download on first use -- but doing it here turns a surprise
# multi-GB wait in the middle of someone's first segmentation into a known cost up front.
# All four by default, about 2.5 GB, so every model the dialog offers works offline
# afterwards. -SkipCpsam drops the largest if you only ever use cyto3.
if ($SkipWeights) {
    SaySkip 'skipped (-SkipWeights)'
} elseif ($DryRun) {
    SayDo 'would fetch: cyto3 (25 MB), nuclei (25 MB), Phikon-v2 (1.2 GB)'
    if ($SkipCpsam) { SaySkip 'cpsam (1.23 GB) skipped (-SkipCpsam) -- it will download on first use' }
    else { SayDo 'would also fetch cpsam (1.23 GB)' }
} else {
    # cellpose 3 exposes models.model_path(); cellpose 4 renamed it to cache_model_path().
    if ($PyCp3 -and (Test-Path $PyCp3)) {
        SayDo 'cyto3 and nuclei (the default soma and nucleus models)'
        # cellpose 3 calls it model_path(); cellpose 4 renamed it cache_model_path(). Both
        # return the local path and download first if it is missing.
        $r = RunPy $PyCp3 @'
from cellpose import models
print("cyto3:", models.model_path("cyto3"))
print("nuclei:", models.model_path("nuclei"))
'@
        if ($r.Code -eq 0) { SayOk "cyto3 + nuclei ready"; foreach ($l in ($r.Text -split "`r?`n")) { Say "         $l" } }
        else { SayWarn 'could not pre-fetch the cellpose 3 weights; they will download on first use' }
    }
    if ((-not $SkipCpsam) -and $PySeg -and (Test-Path $PySeg)) {
        SayDo 'cpsam (1.23 GB)'
        $r = RunPy $PySeg @'
from cellpose import models
print("cpsam:", models.cache_model_path("cpsam"))
'@
        if ($r.Code -eq 0) { SayOk "cpsam ready -- $($r.Text)" }
        else { SayWarn 'could not pre-fetch cpsam; it will download on first use' }
    } elseif ($SkipCpsam) {
        SaySkip 'cpsam (1.23 GB) skipped (-SkipCpsam) -- it will download the first time you pick Cellpose-SAM'
    }
    if ($PySeg -and (Test-Path $PySeg)) {
        SayDo "Phikon-v2 (1.2 GB, the classifier's frozen vision transformer)"
        $r = RunPy $PySeg "from transformers import AutoImageProcessor, AutoModel`nAutoImageProcessor.from_pretrained('$PHIKON')`nAutoModel.from_pretrained('$PHIKON')`nprint('phikon-v2 cached')"
        if ($r.Code -eq 0) { SayOk 'Phikon-v2 ready' }
        else { SayWarn 'could not pre-fetch Phikon-v2; it will download on the first classification run' }
    }
}

# =======================================================================================
SayHead 'Step 7 of 7: does it work?'
# =======================================================================================
# The project tests itself. These harnesses RUN the code rather than just parsing it --
# Groovy resolves names at runtime, so a script that compiles can still crash on click.
$testsDir = Join-Path $ScriptsDir 'tests'

# The harnesses used to hold an absolute path to the development machine's checkout, so on
# any other computer this step was skipped: they would have failed on paths and said nothing
# about the code. They now find the scripts relative to themselves, and test_portable_paths
# is here to prove it -- it is the harness that covers the whole class of bug.
$stray = @()
if (Test-Path $testsDir) {
    $stray = @(Select-String -Path (Join-Path $testsDir '*.groovy') -Pattern 'C:/Users/(Labsfs|lababr)' -ErrorAction SilentlyContinue)
}
if ($stray.Count -gt 0) {
    SayWarn "$($stray.Count) line(s) under tests\ still name one Windows account:"
    $stray | Select-Object -First 5 | ForEach-Object { Say "         $($_.Filename):$($_.LineNumber)" }
    AddTodo 'A harness names one Windows account, so it can only pass on that machine.'
}

if ($SkipVerify -or $DryRun) {
    SaySkip 'skipped'
} elseif (-not $QuPathConsole) {
    SaySkip 'no QuPath console executable to run the harnesses with'
} else {
    foreach ($t in @('compile_only', 'test_portable_paths', 'test_gui_all', 'test_region_boundary')) {
        $f = Join-Path $testsDir "$t.groovy"
        if (-not (Test-Path $f)) { SaySkip "$t -- not present"; continue }
        Say "  > $t"
        $out = & $QuPathConsole script $f
        $txt = ($out | Out-String)
        if ($LASTEXITCODE -eq 0) {
            $summary = @($txt -split "`r?`n" | Where-Object { $_ -match 'checks passed|combinations OK|script\(s\) correct|All exist' }) | Select-Object -Last 1
            if (-not $summary) {
                # compile_only prints one "OK <script>" line each and no total, so count them.
                $okCount = @($txt -split "`r?`n" | Where-Object { $_ -match '^OK\s' }).Count
                if ($okCount -gt 0) { $summary = "$okCount scripts OK" } else { $summary = 'passed' }
            }
            SayOk "$t -- $($summary.Trim())"
        } else {
            SayWarn "$t FAILED (exit $LASTEXITCODE). Last lines:"
            @($txt -split "`r?`n" | Where-Object { $_.Trim() -ne '' } | Select-Object -Last 6) | ForEach-Object { Say "         $_" }
            AddTodo "Harness $t failed -- see CLAUDE.md for what it covers."
        }
    }
}

# =======================================================================================
Say ''
Say '================================================================'
if ($DryRun) {
    Write-Host ' DRY RUN finished. Nothing was changed.' -ForegroundColor Magenta
    Write-Host ' Re-run without -DryRun to apply the [do] items above.' -ForegroundColor Magenta
} else {
    Write-Host ' Setup finished.' -ForegroundColor Green
}
Say '================================================================'

Say ''
Say 'STILL TO DO BY HAND -- these cannot be automated:'
Say ''
Say '  1. Restart QuPath, then check Extensions > Cellpose is listed.'
Say '     If anything later complains about a folder, run qupath_check_paths.groovy'
Say '     (Automate > User scripts): it prints every path resolved on this machine.'
Say '  2. File > Project > Create project, then add your .vsi. When QuPath asks'
Say '     which series, pick the one named like "40x_BF_01" -- NOT "label" and'
Say '     NOT "overview". Those are small thumbnail series in the same file, and'
Say '     measuring them gives answers at the wrong scale.'
Say '  3. Run qupath_setup_classes.groovy once (Automate > User scripts) to add the'
Say '     seven cell-type classes, then SAVE the project with Ctrl+S. The class list'
Say '     belongs to the QuPath window, not the project, and QuPath writes'
Say '     window -> project on save -- so without the save it does not persist.'
Say '  4. Prove the whole chain: open the image, draw a small rectangle, select it,'
Say '     and run Segment cells with cyto3. Outlines in about a minute means the'
Say '     config, junction, extension, conda environment, GPU and weights all work.'

if ($script:Todo.Count -gt 0) {
    Say ''
    Write-Host 'ALSO NOTED:' -ForegroundColor Yellow
    foreach ($t in $script:Todo) { Write-Host "  - $t" -ForegroundColor Yellow }
}
if ($script:Problems.Count -gt 0) {
    Say ''
    Write-Host 'THINGS THAT FAILED:' -ForegroundColor Red
    foreach ($p in $script:Problems) { Write-Host "  - $p" -ForegroundColor Red }
}
Say ''
Say "Everything printed above is also in: $LogFile"
Say 'If you are asking someone else why it failed, send that file -- it has conda'
Say 'and pip''s own error messages, which scroll past and vanish with the window.'
Say ''
Say 'Full detail, and what to do when something fails: INSTALL.md'
Say ''
if ($script:Transcribing) { try { Stop-Transcript | Out-Null } catch { } }
if ($script:Problems.Count -gt 0) { exit 1 }
