<#
.SYNOPSIS
    Watches the public ParserNews site from outside the server and reports outages to Telegram.

.DESCRIPTION
    The app's own DispatchHealthMonitor can report "the pipeline is alive but silent". It cannot
    report "the server is gone", because it dies with it — a power cut takes down the monitor, the
    Cloudflare tunnel and Tailscale together, so nothing is left to raise a hand. This script runs
    on a different machine and closes that gap.

    It deliberately distinguishes three states rather than two:

      * site answering            -> healthy, clear any outage in progress
      * site not answering, but
        this machine has no
        internet either           -> unknown; make no claim and change no state
      * site not answering while
        this machine is online    -> outage; alert once past the grace period

    The middle case is the one that matters in practice: a power cut usually takes the router with
    the server, so a naive checker would blame the server for its own blindness, and every local
    network blip would page the user.

    Alerts are sent once per outage, with an optional reminder for a long one, and a recovery
    message that states how long the site was unreachable.

.PARAMETER Url
    Page to probe. Defaults to the login page, which answers without credentials. Any HTTP reply
    below 500 counts as "the app is serving" — including 401/302 from Spring Security, which prove
    the app is up. 5xx covers both the app failing and Cloudflare's 52x/53x "origin unreachable".

.PARAMETER EnvFile
    File holding TELEGRAM_BOT_TOKEN and TELEGRAM_CHAT_ID. Defaults to the repository .env, which is
    gitignored. Credentials are never written to the repo, the state file or the log.

.PARAMETER DownAfterMinutes
    How long the site must stay unreachable before the first alert. Absorbs restarts and deploys.

.PARAMETER RepeatHours
    Reminder interval while an outage continues. 0 disables reminders.

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File site-watchdog.ps1 -WhatIfNotify
    Runs one check and prints what it would send, without sending anything.
#>
[CmdletBinding()]
param(
    [string] $Url = 'https://parsernews.wwwho.lol/login',
    [string] $EnvFile,
    [string] $StateDir = (Join-Path $env:LOCALAPPDATA 'ParserNewsWatchdog'),
    [int]    $DownAfterMinutes = 15,
    [int]    $RepeatHours = 6,
    [int]    $TimeoutSec = 20,
    # Used only to tell "the site is down" apart from "this machine is offline".
    [string] $ConnectivityUrl = 'https://www.cloudflare.com/cdn-cgi/trace',
    [switch] $WhatIfNotify
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12

if (-not $EnvFile) {
    $EnvFile = Join-Path (Split-Path -Parent (Split-Path -Parent $PSScriptRoot)) '.env'
}

$stateFile = Join-Path $StateDir 'state.json'
$logFile = Join-Path $StateDir 'watchdog.log'
if (-not (Test-Path $StateDir)) { New-Item -ItemType Directory -Path $StateDir -Force | Out-Null }

function Write-Log {
    param([string] $Message)
    $line = '{0} {1}' -f (Get-Date).ToString('yyyy-MM-dd HH:mm:ss'), $Message
    Write-Verbose $line
    try {
        # Keep the log from growing without bound; this runs every few minutes forever.
        if ((Test-Path $logFile) -and ((Get-Item $logFile).Length -gt 1MB)) {
            $keep = Get-Content $logFile -Tail 2000
            Set-Content -Path $logFile -Value $keep -Encoding utf8
        }
        Add-Content -Path $logFile -Value $line -Encoding utf8
    } catch {
        # A log we cannot write must never stop the check itself.
    }
}

<#
    Probes a URL and reports whether an HTTP server answered at all. A 4xx or a redirect still
    means the app is serving, so the distinction drawn here is "answered" vs "no answer", with 5xx
    folded into "no answer" because that is what a dead origin behind Cloudflare looks like.
#>
function Test-Endpoint {
    param([string] $Target, [int] $Timeout)
    try {
        $response = Invoke-WebRequest -Uri $Target -TimeoutSec $Timeout -UseBasicParsing -MaximumRedirection 5
        return [pscustomobject]@{ Alive = ($response.StatusCode -lt 500); Status = [int] $response.StatusCode; Detail = '' }
    } catch {
        $webResponse = $null
        if ($_.Exception.PSObject.Properties.Name -contains 'Response') { $webResponse = $_.Exception.Response }
        if ($webResponse -and ($webResponse.PSObject.Properties.Name -contains 'StatusCode')) {
            $code = [int] $webResponse.StatusCode
            return [pscustomobject]@{ Alive = ($code -lt 500); Status = $code; Detail = ('HTTP {0}' -f $code) }
        }
        $reason = $_.Exception.Message
        if ($reason.Length -gt 200) { $reason = $reason.Substring(0, 200) }
        return [pscustomobject]@{ Alive = $false; Status = 0; Detail = $reason }
    }
}

function Get-TelegramConfig {
    param([string] $Path)
    if (-not (Test-Path $Path)) { throw ('Env file not found: {0}' -f $Path) }
    $token = $null
    $chat = $null
    foreach ($line in Get-Content $Path) {
        if ($line -match '^\s*TELEGRAM_BOT_TOKEN\s*=\s*(.+?)\s*$') { $token = $Matches[1] }
        if ($line -match '^\s*TELEGRAM_CHAT_ID\s*=\s*(.+?)\s*$') { $chat = $Matches[1] }
    }
    if (-not $token -or -not $chat) { throw ('TELEGRAM_BOT_TOKEN / TELEGRAM_CHAT_ID missing from {0}' -f $Path) }
    return [pscustomobject]@{ Token = $token; ChatId = $chat }
}

function Send-Telegram {
    param([string] $Html)
    if ($WhatIfNotify) {
        Write-Host '--- would send to Telegram ---'
        Write-Host $Html
        Write-Log ('DRY-RUN notify: {0}' -f ($Html -replace '\s+', ' '))
        return
    }
    $config = Get-TelegramConfig -Path $EnvFile
    $uri = 'https://api.telegram.org/bot{0}/sendMessage' -f $config.Token
    $body = @{
        chat_id                  = $config.ChatId
        text                     = $Html
        parse_mode               = 'HTML'
        disable_web_page_preview = 'true'
    }
    # Never let the token reach the log, even inside an error message.
    try {
        Invoke-RestMethod -Uri $uri -Method Post -Body $body -TimeoutSec 30 | Out-Null
        Write-Log 'Telegram notification sent'
    } catch {
        $safe = $_.Exception.Message -replace [regex]::Escape($config.Token), '<token>'
        Write-Log ('Telegram send FAILED: {0}' -f $safe)
        throw ('Telegram send failed: {0}' -f $safe)
    }
}

function Read-State {
    if (-not (Test-Path $stateFile)) {
        return [pscustomobject]@{ firstFailureUtc = ''; downAlertSent = $false; lastAlertUtc = '' }
    }
    try {
        $raw = Get-Content $stateFile -Raw
        if (-not $raw.Trim()) { throw 'empty' }
        $parsed = $raw | ConvertFrom-Json
        foreach ($field in 'firstFailureUtc', 'downAlertSent', 'lastAlertUtc') {
            if (-not ($parsed.PSObject.Properties.Name -contains $field)) {
                $parsed | Add-Member -NotePropertyName $field -NotePropertyValue '' -Force
            }
        }
        return $parsed
    } catch {
        # A corrupt state file would otherwise wedge the watchdog permanently.
        Write-Log 'State file unreadable — starting from a clean state'
        return [pscustomobject]@{ firstFailureUtc = ''; downAlertSent = $false; lastAlertUtc = '' }
    }
}

function Save-State {
    param($State)
    $State | ConvertTo-Json -Depth 4 | Set-Content -Path $stateFile -Encoding utf8
}

function Format-Duration {
    param([TimeSpan] $Span)
    if ($Span.TotalMinutes -lt 60) { return ('{0} мин' -f [int] $Span.TotalMinutes) }
    $hours = [int] [Math]::Floor($Span.TotalHours)
    $minutes = $Span.Minutes
    if ($minutes -eq 0) { return ('{0} ч' -f $hours) }
    return ('{0} ч {1} мин' -f $hours, $minutes)
}

function ConvertTo-HtmlText {
    param([string] $Text)
    return ($Text -replace '&', '&amp;' -replace '<', '&lt;' -replace '>', '&gt;')
}

# --- the check itself -------------------------------------------------------------------------

$state = Read-State
$now = [DateTime]::UtcNow
$site = Test-Endpoint -Target $Url -Timeout $TimeoutSec

if ($site.Alive) {
    if ($state.firstFailureUtc) {
        $downSince = [DateTime]::Parse($state.firstFailureUtc, $null, 'RoundtripKind')
        $outage = $now - $downSince
        Write-Log ('UP (HTTP {0}) after {1} down' -f $site.Status, (Format-Duration $outage))
        if ($state.downAlertSent) {
            $message = '✅ <b>ParserNews снова доступен</b>{0}Сайт не отвечал {1} — с {2} до {3}.{0}{0}Если это было отключение света, стек поднимается сам. Стоит проверить, что алерты пошли.' -f "`n", (Format-Duration $outage), $downSince.ToLocalTime().ToString('dd.MM HH:mm'), $now.ToLocalTime().ToString('HH:mm')
            Send-Telegram -Html $message
        }
    } else {
        Write-Log ('UP (HTTP {0})' -f $site.Status)
    }
    $state.firstFailureUtc = ''
    $state.downAlertSent = $false
    $state.lastAlertUtc = ''
    Save-State -State $state
    exit 0
}

# The site did not answer. Before blaming it, make sure this machine can reach anything at all —
# during a power cut the router usually goes down with the server, and a checker that cannot see
# the internet knows nothing about the server's state.
$reference = Test-Endpoint -Target $ConnectivityUrl -Timeout $TimeoutSec
if (-not $reference.Alive) {
    Write-Log ('UNKNOWN — site unreachable ({0}) but this machine is offline too; no claim made' -f $site.Detail)
    exit 0
}

if (-not $state.firstFailureUtc) {
    $state.firstFailureUtc = $now.ToString('o')
    Save-State -State $state
    Write-Log ('DOWN ({0}) — grace period started' -f $site.Detail)
    exit 0
}

$downSince = [DateTime]::Parse($state.firstFailureUtc, $null, 'RoundtripKind')
$downFor = $now - $downSince
Write-Log ('DOWN ({0}) for {1}' -f $site.Detail, (Format-Duration $downFor))

if ($downFor.TotalMinutes -lt $DownAfterMinutes) { exit 0 }

$shouldNotify = $false
if (-not $state.downAlertSent) {
    $shouldNotify = $true
} elseif ($RepeatHours -gt 0 -and $state.lastAlertUtc) {
    $lastAlert = [DateTime]::Parse($state.lastAlertUtc, $null, 'RoundtripKind')
    if (($now - $lastAlert).TotalHours -ge $RepeatHours) { $shouldNotify = $true }
}

if ($shouldNotify) {
    $detail = ConvertTo-HtmlText -Text $site.Detail
    if (-not $detail) { $detail = 'нет ответа' }
    $message = '⚠️ <b>ParserNews недоступен</b>{0}Сайт не отвечает {1} (с {2}).{0}Что отвечает: {3}{0}{0}Алерты в это время не идут. Если это свет — стек поднимется сам, сообщу о восстановлении.' -f "`n", (Format-Duration $downFor), $downSince.ToLocalTime().ToString('dd.MM HH:mm'), $detail
    Send-Telegram -Html $message
    $state.downAlertSent = $true
    $state.lastAlertUtc = $now.ToString('o')
    Save-State -State $state
}

exit 1
