param(
  [string]$Spec = (Join-Path $PSScriptRoot 'spec.json'),
  [Parameter(Mandatory=$true)][string]$Out,
  [string]$Title = 'PanelFM 播放器图标（24 网格）'
)
# 预览渲染：WPF Geometry.Parse 与 Compose PathParser 使用同一套 SVG 路径语法，
# 因此这里画出来的形状就是 App 里画出来的形状。
Add-Type -AssemblyName PresentationCore,PresentationFramework,WindowsBase
$ErrorActionPreference = 'Stop'
if (-not [System.IO.Path]::IsPathRooted($Out)) { $Out = Join-Path $PWD.Path $Out }

$json = Get-Content -Raw -Path $Spec | ConvertFrom-Json
$map = @{}
foreach ($g in $json.glyphs) { $map[$g.name] = $g }

function Brush($hex) { [System.Windows.Media.BrushConverter]::new().ConvertFromString($hex) }
$fg      = Brush '#ffffff'
$bg      = Brush '#111417'
$cardBg  = Brush '#1e2226'
$videoBg = Brush '#4a5158'
$labelFg = Brush '#9aa0a6'
$font    = New-Object System.Windows.Media.Typeface('Segoe UI')
$fontDigit = New-Object System.Windows.Media.Typeface(
  (New-Object System.Windows.Media.FontFamily('Segoe UI')),
  [System.Windows.FontStyles]::Normal,
  [System.Windows.FontWeights]::Bold,
  [System.Windows.FontStretches]::Normal)

function Text($s, $tf, $size, $brush, $maxW) {
  New-Object System.Windows.Media.FormattedText($s,
    [System.Globalization.CultureInfo]::InvariantCulture,
    [System.Windows.FlowDirection]::LeftToRight, $tf, $size, $brush, 1.0)
}

function Draw-Glyph($dc, $g, $x, $y, $px, $brush) {
  if (-not $g) { return }
  $k = ([double]$px) / 24.0
  $dc.PushTransform((New-Object System.Windows.Media.TranslateTransform([double]$x, [double]$y)))
  $dc.PushTransform((New-Object System.Windows.Media.ScaleTransform($k, $k)))
  $pen = New-Object System.Windows.Media.Pen($brush, ([double]$g.sw))
  $pen.StartLineCap = [System.Windows.Media.PenLineCap]::Round
  $pen.EndLineCap   = [System.Windows.Media.PenLineCap]::Round
  $pen.LineJoin     = [System.Windows.Media.PenLineJoin]::Round
  foreach ($p in $g.paths) {
    $geom = [System.Windows.Media.Geometry]::Parse($p)
    if ($g.mode -eq 'fill') { $dc.DrawGeometry($brush, $null, $geom) }
    else { $dc.DrawGeometry($null, $pen, $geom) }
  }
  if ($g.digits) {
    $ds = if ($g.digitSize) { [double]$g.digitSize } else { 8.6 }
    $dy = if ($g.digitY) { [double]$g.digitY } else { 12.0 }
    $ft = Text $g.digits $fontDigit $ds $brush 24
    $ft.TextAlignment = [System.Windows.TextAlignment]::Center
    $ft.MaxTextWidth = 24
    $dc.DrawText($ft, ([System.Windows.Point]::new(0, [double]($dy - $ft.Height / 2))))
  }
  $dc.Pop(); $dc.Pop()
}

$scale = 2.0
$W = 680.0
$cols = 6
$cardW = 104.0
$cardH = 112.0
$gap = 8.0
$marginX = ($W - ($cols * $cardW + ($cols - 1) * $gap)) / 2.0
$headerH = 42.0

$names = @($json.glyphs | ForEach-Object { $_.name })
$rows = [math]::Ceiling($names.Count / $cols)
$gridH = $rows * ($cardH + $gap)

$rampNames = @('Play','Pause','Previous','Next','Shuffle','PlayOrder','RepeatOne','Lock','Volume')
$sizes = @(16, 24, 32)
$rampRowH = 46.0
$rampH = $rampNames.Count * $rampRowH + 40
$height = $headerH + $gridH + $rampH + 16

$visual = New-Object System.Windows.Media.DrawingVisual
$dc = $visual.RenderOpen()
$dc.DrawRectangle($bg, $null, ([System.Windows.Rect]::new(0, 0, $W, $height)))

$ft = Text $Title $font 13 $fg 600
$dc.DrawText($ft, ([System.Windows.Point]::new($marginX, 14)))

$y = $headerH
for ($i = 0; $i -lt $names.Count; $i++) {
  $col = $i % $cols
  $row = [math]::Floor($i / $cols)
  $x = $marginX + $col * ($cardW + $gap)
  $cy = $y + $row * ($cardH + $gap)
  $dc.DrawRoundedRectangle($cardBg, $null, ([System.Windows.Rect]::new($x, $cy, $cardW, $cardH)), 10, 10)
  $px = 44.0
  Draw-Glyph $dc $map[$names[$i]] ([double]($x + ($cardW - $px) / 2)) ([double]($cy + 10)) $px $fg
  $lt = Text $names[$i] $font 10.5 $labelFg 120
  $lt.TextAlignment = [System.Windows.TextAlignment]::Center
  $lt.MaxTextWidth = $cardW
  $dc.DrawText($lt, ([System.Windows.Point]::new($x, [double]($cy + 62))))
}

$ry = $headerH + $gridH + 6
$ht = Text '小尺寸可读性（16 / 24 / 32 dp，深色视频底）' $font 12 $fg 600
$dc.DrawText($ht, ([System.Windows.Point]::new($marginX, $ry)))
$dc.DrawRectangle($videoBg, $null, ([System.Windows.Rect]::new($marginX, $ry + 22, $W - 2 * $marginX, $rampH - 30)))
$lineY = $ry + 30
foreach ($n in $rampNames) {
  $nm = Text $n $font 10.5 $labelFg 120
  $dc.DrawText($nm, ([System.Windows.Point]::new($marginX + 10, [double]($lineY + 12))))
  $cx = $marginX + 120
  foreach ($s in $sizes) {
    Draw-Glyph $dc $map[$n] ([double]$cx) ([double]($lineY + (34 - $s) / 2)) ([double]$s) $fg
    $lb = Text "$s" $font 8.5 $labelFg 40
    $dc.DrawText($lb, ([System.Windows.Point]::new([double]($cx + 2), [double]($lineY + 30))))
    $cx += 56
  }
  $lineY += $rampRowH
}
$dc.Close()

$pw = [int]($W * $scale)
$ph = [int]($height * $scale)
$dpi = 96 * $scale
$rtb = New-Object System.Windows.Media.Imaging.RenderTargetBitmap($pw, $ph, $dpi, $dpi, [System.Windows.Media.PixelFormats]::Pbgra32)
$rtb.Render($visual)
$enc = New-Object System.Windows.Media.Imaging.PngBitmapEncoder
$enc.Frames.Add([System.Windows.Media.Imaging.BitmapFrame]::Create($rtb))
$fs = [System.IO.File]::Create($Out)
$enc.Save($fs)
$fs.Flush()
$fs.Close()
Write-Output "$Out ($pw x $ph)"
