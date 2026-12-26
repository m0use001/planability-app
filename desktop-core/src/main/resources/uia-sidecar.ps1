# Planability desktop UIA sidecar (ASCII only for PS 5.1 encoding sanity).
# Protocol: one JSON object per stdin line {id,cmd,args} -> one JSON line per stdout
# {id,ok,data,err}. Commands: ping list snapshot click setvalue type key shot launch close kill exit.
# Main layer = UI Automation (semantic elements, mostly background-capable); fallback =
# SendInput unicode/keys + PrintWindow screenshots. Owned by pc-b 2026-12-15 (decision #5).
$ErrorActionPreference = 'Stop'
$OutputEncoding = New-Object System.Text.UTF8Encoding($false)
[Console]::OutputEncoding = $OutputEncoding
$reader = New-Object System.IO.StreamReader([Console]::OpenStandardInput(), (New-Object System.Text.UTF8Encoding($false)))
$writer = New-Object System.IO.StreamWriter([Console]::OpenStandardOutput(), (New-Object System.Text.UTF8Encoding($false)))
$writer.AutoFlush = $true

Add-Type -AssemblyName UIAutomationClient
Add-Type -AssemblyName UIAutomationTypes
Add-Type -AssemblyName System.Drawing
Add-Type -AssemblyName System.Windows.Forms

Add-Type -TypeDefinition @'
using System;
using System.Runtime.InteropServices;
using System.Collections.Generic;
public static class U32 {
  [StructLayout(LayoutKind.Sequential)] public struct KEYBDINPUT { public ushort wVk; public ushort wScan; public uint dwFlags; public uint time; public IntPtr dwExtraInfo; }
  [StructLayout(LayoutKind.Sequential)] public struct MOUSEINPUT { public int dx; public int dy; public uint mouseData; public uint dwFlags; public uint time; public IntPtr dwExtraInfo; }
  [StructLayout(LayoutKind.Explicit)] public struct IU { [FieldOffset(0)] public KEYBDINPUT ki; [FieldOffset(0)] public MOUSEINPUT mi; }
  [StructLayout(LayoutKind.Sequential)] public struct INPUT { public uint type; public IU u; }
  [DllImport("user32.dll", SetLastError=true)] static extern uint SendInput(uint n, INPUT[] arr, int cb);
  [DllImport("user32.dll")] public static extern bool SetCursorPos(int x, int y);
  [DllImport("user32.dll")] public static extern bool PrintWindow(IntPtr h, IntPtr hdc, uint flags);
  static INPUT[] One(INPUT i) { return new INPUT[] { i }; }
  public static void Unicode(string s) {
    var list = new List<INPUT>();
    foreach (char c in s) {
      list.Add(new INPUT { type = 1, u = new IU { ki = new KEYBDINPUT { wVk = 0, wScan = c, dwFlags = 4 } } });
      list.Add(new INPUT { type = 1, u = new IU { ki = new KEYBDINPUT { wVk = 0, wScan = c, dwFlags = 12 } } });
    }
    INPUT[] arr = list.ToArray(); if (arr.Length > 0) SendInput((uint)arr.Length, arr, Marshal.SizeOf(typeof(INPUT)));
  }
  public static void Key(ushort vk, bool down) {
    INPUT i = new INPUT { type = 1, u = new IU { ki = new KEYBDINPUT { wVk = vk, dwFlags = down ? 0u : 2u } } };
    SendInput(1, One(i), Marshal.SizeOf(typeof(INPUT)));
  }
  public static void ClickAt(int x, int y) {
    SetCursorPos(x, y);
    INPUT down = new INPUT { type = 0, u = new IU { mi = new MOUSEINPUT { dwFlags = 2 } } };
    INPUT up = new INPUT { type = 0, u = new IU { mi = new MOUSEINPUT { dwFlags = 4 } } };
    SendInput(1, One(down), Marshal.SizeOf(typeof(INPUT)));
    SendInput(1, One(up), Marshal.SizeOf(typeof(INPUT)));
  }
}
'@

$AE = [System.Windows.Automation.AutomationElement]
$TS = [System.Windows.Automation.TreeScope]
$True2 = [System.Windows.Automation.Condition]::TrueCondition
$script:lastEls = New-Object System.Collections.Generic.List[object]
$script:launched = @{}

function CtrlName($el) { $pn = $el.Current.ControlType.ProgrammaticName; return $pn.Substring($pn.LastIndexOf('.') + 1).Replace('ControlType', '') }

function Get-Pat($el, $ident) { try { $p = $el.GetCurrentPattern($ident); if ($p) { return $p } } catch { } return $null }

function Pat-Flags($el) {
  $h = @{}
  if (Get-Pat $el ([System.Windows.Automation.InvokePatternIdentifiers]::Pattern)) { $h['invoke'] = $true }
  if (Get-Pat $el ([System.Windows.Automation.TogglePatternIdentifiers]::Pattern)) { $h['toggle'] = $true }
  if (Get-Pat $el ([System.Windows.Automation.ValuePatternIdentifiers]::Pattern)) { $h['value'] = $true }
  if (Get-Pat $el ([System.Windows.Automation.SelectionItemPatternIdentifiers]::Pattern)) { $h['select'] = $true }
  if (Get-Pat $el ([System.Windows.Automation.ExpandCollapsePatternIdentifiers]::Pattern)) { $h['expand'] = $true }
  if (Get-Pat $el ([System.Windows.Automation.WindowPatternIdentifiers]::Pattern)) { $h['window'] = $true }
  return $h
}

function Rect-Of($r) {
  # UIA 对不可见/虚拟化元素给 Empty 矩形（坐标=Infinity）——[int] 直转会把 "∞" 炸出来（e2e 实锤）；
  # IsEmpty 判 NaN 形状（打包版窗口标题栏阶段实测二次触发）
  if ($r.IsEmpty -or [double]::IsInfinity($r.X) -or [double]::IsNaN($r.X)) { return @(-1, -1, 0, 0) }
  return @([int]$r.X, [int]$r.Y, [int]$r.Width, [int]$r.Height)
}

function Row-Of($el, $i) {
  $r = $el.Current.BoundingRectangle
  return @{
    i = $i; name = [string]$el.Current.Name; type = (CtrlName $el); class = [string]$el.Current.ClassName
    rect = (Rect-Of $r)
    pat = (Pat-Flags $el)
  }
}

function Find-Window($pid_, $title, $hwnd_) {
  $root = $AE::RootElement.FindAll($TS::Children, $True2)
  if ($hwnd_ -gt 0) {
    for ($k = 0; $k -lt $root.Count; $k++) {
      try { if ([int64]$root[$k].Current.NativeWindowHandle -eq $hwnd_) { return $root[$k] } } catch { }
    }
    return $null
  }
  for ($k = 0; $k -lt $root.Count; $k++) {
    $w = $root[$k]
    if ($pid_ -gt 0 -and $w.Current.ProcessId -eq $pid_) { return $w }
    if (-not $pid_ -or $pid_ -eq 0) {
      $n = [string]$w.Current.Name
      if ($title -and $n -and $n.IndexOf($title, [System.StringComparison]::OrdinalIgnoreCase) -ge 0) { return $w }
    }
  }
  return $null
}

function El-At($index) {
  if ($null -eq $index) { throw 'index missing' }
  $i = [int]$index
  if ($i -lt 0 -or $i -ge $script:lastEls.Count) { throw "NO_INDEX:$i (run desktop_snapshot first)" }
  return $script:lastEls[$i]
}

function Vk-Of($tok) {
  $t = ([string]$tok).ToLowerInvariant()
  switch ($t) {
    'ctrl' { return 17 } 'control' { return 17 } 'alt' { return 18 } 'shift' { return 16 } 'win' { return 91 } 'meta' { return 91 }
    'enter' { return 13 } 'return' { return 13 } 'tab' { return 9 } 'esc' { return 27 } 'escape' { return 27 }
    'space' { return 32 } 'backspace' { return 8 } 'back' { return 8 } 'delete' { return 46 } 'del' { return 46 }
    'up' { return 38 } 'down' { return 40 } 'left' { return 37 } 'right' { return 39 }
    'home' { return 36 } 'end' { return 35 } 'pageup' { return 33 } 'pagedown' { return 34 }
    'insert' { return 45 } 'printscreen' { return 44 }
  }
  if ($t -match '^f([1-9]|1[0-2])$') { return 111 + [int]$Matches[1] }
  if ($t.Length -eq 1) {
    $c = [int][char]$t.ToUpperInvariant()[0]
    if (($c -ge 65 -and $c -le 90) -or ($c -ge 48 -and $c -le 57)) { return $c }
  }
  throw "unknown key token: $tok"
}

function Send-Combo($combo) {
  $parts = ([string]$combo).ToLowerInvariant().Split('+') | Where-Object { $_ -ne '' }
  if ($parts.Count -lt 1) { throw 'empty combo' }
  $vks = @($parts | ForEach-Object { Vk-Of $_ })
  $mods = @($vks | Where-Object { $_ -in @(16, 17, 18, 91) })
  $main = @($vks | Where-Object { $_ -notin $mods })
  foreach ($m in $mods) { [U32]::Key([ushort]$m, $true) }
  foreach ($k in $main) { [U32]::Key([ushort]$k, $true); [U32]::Key([ushort]$k, $false) }
  [Array]::Reverse($mods)
  foreach ($m in $mods) { [U32]::Key([ushort]$m, $false) }
  return @{ sent = $combo }
}

function Invoke-Cmd($cmd, $a) {
  switch ($cmd) {
    'ping' { return 'pong' }
    'list' {
      $rows = @()
      foreach ($w in $AE::RootElement.FindAll($TS::Children, $True2)) {
        $h = 0
        try { $h = [int64]$w.Current.NativeWindowHandle } catch { }
        $rows += @{ name = [string]$w.Current.Name; class = [string]$w.Current.ClassName; pid = [int]$w.Current.ProcessId; hwnd = $h; rect = (Rect-Of $w.Current.BoundingRectangle) }
      }
      return $rows
    }
    'snapshot' {
      $win = Find-Window ([int]$a.pid) ([string]$a.title) ([int64]$a.hwnd)
      if (-not $win) { return @{ error = 'NO_WINDOW' } }
      $max = [int]$a.max; if (-not $max -or $max -lt 1) { $max = 300 }
      # PS 5.1 取不了 UIA walker 静态字段（GetField 也拿不到）——FindAll(Descendants) 一步到位，
      # 超上限截断并如实报 truncated（真机 e2e 实测 2026-12-15）
      $desc = $win.FindAll([System.Windows.Automation.TreeScope]::Descendants, $True2)
      $els = New-Object System.Collections.Generic.List[object]
      $els.Add($win) | Out-Null
      $trunc = $false
      $take = [Math]::Min($desc.Count, $max - 1)
      if ($desc.Count + 1 -gt $max) { $trunc = $true }
      for ($k = 0; $k -lt $take; $k++) { $els.Add($desc[$k]) | Out-Null }
      $script:lastEls = $els
      $rows = @()
      for ($i = 0; $i -lt $els.Count; $i++) { $rows += Row-Of $els[$i] $i }
      return @{ nodes = $rows; truncated = $trunc; window = [string]$win.Current.Name }
    }
    'click' {
      $el = El-At $a.index
      $p = Get-Pat $el ([System.Windows.Automation.InvokePatternIdentifiers]::Pattern)
      if ($p) { $p.Invoke(); return @{ done = 'invoke' } }
      $t = Get-Pat $el ([System.Windows.Automation.TogglePatternIdentifiers]::Pattern)
      if ($t) { $t.Toggle(); return @{ done = 'toggle' } }
      $s = Get-Pat $el ([System.Windows.Automation.SelectionItemPatternIdentifiers]::Pattern)
      if ($s) { $s.Select(); return @{ done = 'select' } }
      $e = Get-Pat $el ([System.Windows.Automation.ExpandCollapsePatternIdentifiers]::Pattern)
      if ($e) { $e.Expand(); return @{ done = 'expand' } }
      $r = $el.Current.BoundingRectangle
      if ($r.Width -le 0 -or $r.Height -le 0) { return @{ error = 'NO_HITBOX' } }
      [U32]::ClickAt([int]($r.X + $r.Width / 2), [int]($r.Y + $r.Height / 2))
      return @{ done = 'coordclick'; note = 'fallback coordinate click; window may need focus' }
    }
    'setvalue' {
      $el = El-At $a.index
      $v = Get-Pat $el ([System.Windows.Automation.ValuePatternIdentifiers]::Pattern)
      if ($v) { try { $v.SetValue([string]$a.text); return @{ done = 'value' } } catch { } }
      try { $el.SetFocus() } catch { }
      [U32]::Unicode([string]$a.text)
      return @{ done = 'typed'; note = 'value pattern unavailable, used focused input' }
    }
    'type' {
      if ($null -ne $a.index) {
        $el = El-At $a.index
        try { $el.SetFocus() } catch { }
      }
      $txt = [string]$a.text
      $parts = $txt -split "`n"
      for ($j = 0; $j -lt $parts.Count; $j++) {
        if ($parts[$j]) { [U32]::Unicode($parts[$j]) }
        if ($j -lt $parts.Count - 1) { [U32]::Key(13, $true); [U32]::Key(13, $false) }
      }
      return @{ done = 'typed'; chars = $txt.Length }
    }
    'key' { return Send-Combo $a.combo }
    'shot' {
      $dir = [string]$a.dir
      if (-not (Test-Path $dir)) { New-Item -ItemType Directory -Path $dir | Out-Null }
      $path = Join-Path $dir ('ui-' + (Get-Date -Format 'yyyyMMdd-HHmmss-fff') + '.png')
      $bounds = $null; $hwnd = [IntPtr]::Zero
      if ($a.full) {
        $bounds = [System.Windows.Forms.SystemInformation]::VirtualScreen
      } else {
        $win = Find-Window ([int]$a.pid) ([string]$a.title) ([int64]$a.hwnd)
        if (-not $win) { return @{ error = 'NO_WINDOW' } }
        $r = $win.Current.BoundingRectangle
        $bounds = [System.Drawing.Rectangle]::FromLTRB([int]$r.X, [int]$r.Y, [int]($r.X + $r.Width), [int]($r.Y + $r.Height))
        try { $hwnd = [IntPtr]$win.Current.NativeWindowHandle } catch { }
      }
      if ($bounds.Width -lt 1 -or $bounds.Height -lt 1) { return @{ error = 'ZERO_RECT' } }
      $bmp = New-Object System.Drawing.Bitmap($bounds.Width, $bounds.Height)
      $g = [System.Drawing.Graphics]::FromImage($bmp)
      $okWin = $false
      if ($hwnd -ne [IntPtr]::Zero) {
        $dc = $g.GetHdc()
        try { $okWin = [U32]::PrintWindow($hwnd, $dc, 2) } catch { }
        $g.ReleaseHdc($dc) | Out-Null
      }
      if (-not $okWin) { $g.CopyFromScreen($bounds.X, $bounds.Y, 0, 0, $bounds.Size) }
      $g.Dispose()
      $bmp.Save($path, [System.Drawing.Imaging.ImageFormat]::Png)
      $bmp.Dispose()
      return @{ path = $path; via = $(if ($okWin) { 'printwindow' } else { 'screencopy' }) }
    }
    'launch' {
      $proc = Start-Process -FilePath ([string]$a.target) -PassThru
      $script:launched[[int]$proc.Id] = $true
      return @{ pid = [int]$proc.Id }
    }
    'close' {
      $win = Find-Window ([int]$a.pid) ([string]$a.title) ([int64]$a.hwnd)
      if (-not $win) { return @{ error = 'NO_WINDOW' } }
      $wp = Get-Pat $win ([System.Windows.Automation.WindowPatternIdentifiers]::Pattern)
      if ($wp) { $wp.Close(); return @{ done = 'close' } }
      return @{ error = 'NO_WINDOW_PATTERN' }
    }
    'closeidx' {
      # 按 snapshot 编号关窗：单实例应用（记事本）一个 pid 挂多条窗口时，
      # pid 寻址会关错——只有快照里的具体元素才是「我自己那条」（e2e 实测教训）
      $el = El-At $a.index
      $wp = Get-Pat $el ([System.Windows.Automation.WindowPatternIdentifiers]::Pattern)
      if ($wp) { $wp.Close(); return @{ done = 'close' } }
      return @{ error = 'NO_WINDOW_PATTERN' }
    }
    'closehwnd' {
      # 窗口句柄=唯一身份（同 pid 同标题的多个「无标题」也能精确区分）
      $h = [int64]$a.hwnd
      foreach ($w in $AE::RootElement.FindAll($TS::Children, $True2)) {
        try {
          if ([int64]$w.Current.NativeWindowHandle -eq $h) {
            $wp = Get-Pat $w ([System.Windows.Automation.WindowPatternIdentifiers]::Pattern)
            if ($wp) { $wp.Close(); return @{ done = 'close' } }
            return @{ error = 'NO_WINDOW_PATTERN' }
          }
        } catch { }
      }
      return @{ error = 'NO_WINDOW' }
    }
    'kill' {
      $p = [int]$a.pid
      if (-not $script:launched.ContainsKey($p)) { return @{ error = 'NOT_LAUNCHED_BY_ME' } }
      Stop-Process -Id $p -Force -ErrorAction SilentlyContinue
      return @{ done = 'kill' }
    }
    'exit' { return 'bye' }
    default { throw "unknown cmd: $cmd" }
  }
}

function Write-Resp($id, $ok, $data, $err) {
  $obj = @{ id = $id; ok = [bool]$ok; data = $data }
  if ($err) { $obj['err'] = [string]$err }
  $json = ConvertTo-Json -InputObject $obj -Compress -Depth 8
  $writer.WriteLine($json)
}

$done = $false
while (-not $done) {
  $line = $reader.ReadLine()
  if ($null -eq $line) { break }
  $line = $line.Trim()
  if ($line -eq '') { continue }
  $rid = -1
  try {
    $req = ConvertFrom-Json $line
    $rid = [int]$req.id
    $args2 = $req.args
    if ($null -eq $args2) { $args2 = @{} }
    $data = Invoke-Cmd ([string]$req.cmd) $args2
    Write-Resp $rid $true $data $null
    if (([string]$req.cmd) -eq 'exit') { $done = $true }
  } catch {
    Write-Resp $rid $false $null $_.Exception.Message
  }
}
$writer.Flush()
