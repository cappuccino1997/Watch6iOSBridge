$ErrorActionPreference = "Stop"

Add-Type -AssemblyName System.Drawing

$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$rootDir = Split-Path -Parent $scriptDir
$assetsDir = Join-Path $rootDir "ios-companion\Resources\Assets.xcassets"
$appIconDir = Join-Path $assetsDir "AppIcon.appiconset"
$bridgeLogoDir = Join-Path $assetsDir "BridgeLogo.imageset"

New-Item -ItemType Directory -Force -Path $appIconDir | Out-Null
New-Item -ItemType Directory -Force -Path $bridgeLogoDir | Out-Null

function New-RoundedRectPath {
    param([float]$X, [float]$Y, [float]$W, [float]$H, [float]$Radius)
    $path = New-Object System.Drawing.Drawing2D.GraphicsPath
    $d = $Radius * 2.0
    $path.AddArc($X, $Y, $d, $d, 180, 90)
    $path.AddArc($X + $W - $d, $Y, $d, $d, 270, 90)
    $path.AddArc($X + $W - $d, $Y + $H - $d, $d, $d, 0, 90)
    $path.AddArc($X, $Y + $H - $d, $d, $d, 90, 90)
    $path.CloseFigure()
    return $path
}

function Render-WatchBridgeArtwork {
    param([int]$Size)

    # 24-bit RGB without alpha channel (Apple App Store & actool requirement)
    $bmp = New-Object System.Drawing.Bitmap($Size, $Size, [System.Drawing.Imaging.PixelFormat]::Format24bppRgb)
    $g = [System.Drawing.Graphics]::FromImage($bmp)
    $g.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::HighQuality
    $g.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
    $g.PixelOffsetMode = [System.Drawing.Drawing2D.PixelOffsetMode]::HighQuality

    $s = [float]$Size
    $rect = New-Object System.Drawing.RectangleF(0, 0, $s, $s)

    # 1. Midnight Sapphire diagonal gradient background
    $bgP1 = New-Object System.Drawing.PointF(0, 0)
    $bgP2 = New-Object System.Drawing.PointF($s, $s)
    $bgC1 = [System.Drawing.Color]::FromArgb(7, 13, 31)
    $bgC2 = [System.Drawing.Color]::FromArgb(9, 21, 46)
    $bgBrush = New-Object System.Drawing.Drawing2D.LinearGradientBrush($bgP1, $bgP2, $bgC1, $bgC2)
    $blend = New-Object System.Drawing.Drawing2D.ColorBlend(3)
    $blend.Colors = @(
        ([System.Drawing.Color]::FromArgb(7, 13, 31)),
        ([System.Drawing.Color]::FromArgb(16, 42, 94)),
        ([System.Drawing.Color]::FromArgb(9, 21, 46))
    )
    $blend.Positions = @([float]0.0, [float]0.52, [float]1.0)
    $bgBrush.InterpolationColors = $blend
    $g.FillRectangle($bgBrush, $rect)
    $bgBrush.Dispose()

    # 2. Central Cyan ambient glow
    $glowPath = New-Object System.Drawing.Drawing2D.GraphicsPath
    $glowPath.AddEllipse($s * 0.08, $s * 0.12, $s * 0.84, $s * 0.76)
    $pgb = New-Object System.Drawing.Drawing2D.PathGradientBrush($glowPath)
    $pgb.CenterColor = [System.Drawing.Color]::FromArgb(90, 56, 189, 248)
    $pgb.SurroundColors = @([System.Drawing.Color]::FromArgb(0, 7, 13, 31))
    $g.FillPath($pgb, $glowPath)
    $pgb.Dispose()
    $glowPath.Dispose()

    # 3. Galaxy Watch 6 circular body + straps (left-center)
    $watchCx = $s * 0.355
    $watchCy = $s * 0.54
    $watchR  = $s * 0.215

    $strapW = $s * 0.17
    $strapH = $s * 0.16
    $strapBrush = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(220, 30, 41, 59))
    $topStrap = New-RoundedRectPath ($watchCx - $strapW / 2) ($watchCy - $watchR - $strapH * 0.68) $strapW $strapH ($s * 0.045)
    $botStrap = New-RoundedRectPath ($watchCx - $strapW / 2) ($watchCy + $watchR - $strapH * 0.32) $strapW $strapH ($s * 0.045)
    $g.FillPath($strapBrush, $topStrap)
    $g.FillPath($strapBrush, $botStrap)
    $topStrap.Dispose()
    $botStrap.Dispose()
    $strapBrush.Dispose()

    # Watch dial dark core
    $dialBrush = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(11, 18, 34))
    $g.FillEllipse($dialBrush, $watchCx - $watchR, $watchCy - $watchR, $watchR * 2, $watchR * 2)
    $dialBrush.Dispose()

    # Watch Cyan -> Emerald gradient bezel ring
    $ringP1 = New-Object System.Drawing.PointF(($watchCx - $watchR), ($watchCy - $watchR))
    $ringP2 = New-Object System.Drawing.PointF(($watchCx + $watchR), ($watchCy + $watchR))
    $ringC1 = [System.Drawing.Color]::FromArgb(56, 189, 248)
    $ringC2 = [System.Drawing.Color]::FromArgb(52, 211, 153)
    $ringBrush = New-Object System.Drawing.Drawing2D.LinearGradientBrush($ringP1, $ringP2, $ringC1, $ringC2)
    $ringPen = New-Object System.Drawing.Pen($ringBrush, [Math]::Max(2.0, $s * 0.042))
    $g.DrawEllipse($ringPen, $watchCx - $watchR, $watchCy - $watchR, $watchR * 2, $watchR * 2)
    $ringPen.Dispose()
    $ringBrush.Dispose()

    # Minimalist bright watch hands + center dot
    $handPen = New-Object System.Drawing.Pen([System.Drawing.Color]::FromArgb(240, 248, 255), [Math]::Max(1.5, $s * 0.024))
    $handPen.StartCap = [System.Drawing.Drawing2D.LineCap]::Round
    $handPen.EndCap = [System.Drawing.Drawing2D.LineCap]::Round
    $g.DrawLine($handPen, $watchCx, $watchCy, $watchCx, $watchCy - $watchR * 0.50)
    $g.DrawLine($handPen, $watchCx, $watchCy, $watchCx + $watchR * 0.42, $watchCy + $watchR * 0.24)
    $handPen.Dispose()

    $dotBrush = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(56, 189, 248))
    $dotR = [Math]::Max(1.5, $s * 0.028)
    $g.FillEllipse($dotBrush, $watchCx - $dotR, $watchCy - $dotR, $dotR * 2, $dotR * 2)
    $dotBrush.Dispose()

    # 4. iPhone rounded frame (right-center, slightly elevated)
    $phoneW = $s * 0.275
    $phoneH = $s * 0.50
    $phoneX = $s * 0.575
    $phoneY = $s * 0.26

    $phoneP1 = New-Object System.Drawing.PointF($phoneX, $phoneY)
    $phoneP2 = New-Object System.Drawing.PointF(($phoneX + $phoneW), ($phoneY + $phoneH))
    $phoneC1 = [System.Drawing.Color]::FromArgb(24, 38, 68)
    $phoneC2 = [System.Drawing.Color]::FromArgb(14, 22, 42)
    $phoneBodyBrush = New-Object System.Drawing.Drawing2D.LinearGradientBrush($phoneP1, $phoneP2, $phoneC1, $phoneC2)
    $phonePath = New-RoundedRectPath $phoneX $phoneY $phoneW $phoneH ($s * 0.055)
    $g.FillPath($phoneBodyBrush, $phonePath)

    $phoneBorderPen = New-Object System.Drawing.Pen([System.Drawing.Color]::FromArgb(148, 163, 184), [Math]::Max(1.5, $s * 0.022))
    $g.DrawPath($phoneBorderPen, $phonePath)
    $phoneBorderPen.Dispose()
    $phoneBodyBrush.Dispose()
    $phonePath.Dispose()

    # Dynamic Island pill inside iPhone
    $islandW = $phoneW * 0.42
    $islandH = $s * 0.030
    $islandPath = New-RoundedRectPath ($phoneX + ($phoneW - $islandW) / 2) ($phoneY + $s * 0.038) $islandW $islandH ($islandH / 2)
    $islandBrush = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(226, 232, 240))
    $g.FillPath($islandBrush, $islandPath)
    $islandBrush.Dispose()
    $islandPath.Dispose()

    # Coral-Amber notification / heartbeat card inside iPhone screen
    $cardW = $phoneW * 0.68
    $cardH = $s * 0.145
    $cardX = $phoneX + ($phoneW - $cardW) / 2
    $cardY = $phoneY + $phoneH * 0.34
    $cardPath = New-RoundedRectPath $cardX $cardY $cardW $cardH ($s * 0.03)
    $cardP1 = New-Object System.Drawing.PointF($cardX, $cardY)
    $cardP2 = New-Object System.Drawing.PointF(($cardX + $cardW), ($cardY + $cardH))
    $cardC1 = [System.Drawing.Color]::FromArgb(251, 113, 133)
    $cardC2 = [System.Drawing.Color]::FromArgb(245, 158, 11)
    $cardBrush = New-Object System.Drawing.Drawing2D.LinearGradientBrush($cardP1, $cardP2, $cardC1, $cardC2)
    $g.FillPath($cardBrush, $cardPath)
    $cardBrush.Dispose()
    $cardPath.Dispose()

    # White pulse zigzag on the coral-amber card
    $pulsePen = New-Object System.Drawing.Pen([System.Drawing.Color]::White, [Math]::Max(1.2, $s * 0.018))
    $pulsePen.LineJoin = [System.Drawing.Drawing2D.LineJoin]::Round
    $pulsePen.StartCap = [System.Drawing.Drawing2D.LineCap]::Round
    $pulsePen.EndCap = [System.Drawing.Drawing2D.LineCap]::Round
    $pyMid = $cardY + $cardH * 0.55
    [System.Drawing.PointF[]]$pts = @(
        (New-Object System.Drawing.PointF(($cardX + $cardW * 0.14), $pyMid)),
        (New-Object System.Drawing.PointF(($cardX + $cardW * 0.34), $pyMid)),
        (New-Object System.Drawing.PointF(($cardX + $cardW * 0.45), ($cardY + $cardH * 0.22))),
        (New-Object System.Drawing.PointF(($cardX + $cardW * 0.58), ($cardY + $cardH * 0.82))),
        (New-Object System.Drawing.PointF(($cardX + $cardW * 0.70), $pyMid)),
        (New-Object System.Drawing.PointF(($cardX + $cardW * 0.86), $pyMid))
    )
    $g.DrawLines($pulsePen, $pts)
    $pulsePen.Dispose()

    # 5. Glowing BLE bridge wave arcs connecting Watch 6 <-> iPhone
    $waveCenterX = $s * 0.49
    $waveCenterY = $s * 0.41
    foreach ($factor in @(0.075, 0.135)) {
        $arcR = $s * $factor
        $arcPen = New-Object System.Drawing.Pen([System.Drawing.Color]::FromArgb(230, 56, 189, 248), [Math]::Max(1.5, $s * 0.022))
        $arcPen.StartCap = [System.Drawing.Drawing2D.LineCap]::Round
        $arcPen.EndCap = [System.Drawing.Drawing2D.LineCap]::Round
        $g.DrawArc($arcPen, $waveCenterX - $arcR, $waveCenterY - $arcR, $arcR * 2, $arcR * 2, -55, 110)
        $arcPen.Dispose()
    }

    # Coral-Amber notification badge dot above Watch
    $badgeR = $s * 0.055
    $badgeX = $watchCx + $watchR * 0.65 - $badgeR
    $badgeY = $watchCy - $watchR * 0.88 - $badgeR
    $badgeP1 = New-Object System.Drawing.PointF($badgeX, $badgeY)
    $badgeP2 = New-Object System.Drawing.PointF(($badgeX + $badgeR * 2), ($badgeY + $badgeR * 2))
    $badgeC1 = [System.Drawing.Color]::FromArgb(251, 113, 133)
    $badgeC2 = [System.Drawing.Color]::FromArgb(245, 158, 11)
    $badgeBrush = New-Object System.Drawing.Drawing2D.LinearGradientBrush($badgeP1, $badgeP2, $badgeC1, $badgeC2)
    $g.FillEllipse($badgeBrush, $badgeX, $badgeY, $badgeR * 2, $badgeR * 2)
    $badgePen = New-Object System.Drawing.Pen([System.Drawing.Color]::FromArgb(12, 26, 58), [Math]::Max(1.0, $s * 0.014))
    $g.DrawEllipse($badgePen, $badgeX, $badgeY, $badgeR * 2, $badgeR * 2)
    $badgePen.Dispose()
    $badgeBrush.Dispose()

    $g.Dispose()
    return $bmp
}

$iconSpecs = @(
    @{ file = "Icon-20@2x.png"; size = 40;   pt = "20x20";     scale = "2x"; idiom = "iphone" },
    @{ file = "Icon-20@3x.png"; size = 60;   pt = "20x20";     scale = "3x"; idiom = "iphone" },
    @{ file = "Icon-29@2x.png"; size = 58;   pt = "29x29";     scale = "2x"; idiom = "iphone" },
    @{ file = "Icon-29@3x.png"; size = 87;   pt = "29x29";     scale = "3x"; idiom = "iphone" },
    @{ file = "Icon-40@2x.png"; size = 80;   pt = "40x40";     scale = "2x"; idiom = "iphone" },
    @{ file = "Icon-40@3x.png"; size = 120;  pt = "40x40";     scale = "3x"; idiom = "iphone" },
    @{ file = "Icon-60@2x.png"; size = 120;  pt = "60x60";     scale = "2x"; idiom = "iphone" },
    @{ file = "Icon-60@3x.png"; size = 180;  pt = "60x60";     scale = "3x"; idiom = "iphone" },
    @{ file = "Icon-1024.png";  size = 1024; pt = "1024x1024"; scale = "1x"; idiom = "ios-marketing" }
)

$masterBmp = Render-WatchBridgeArtwork -Size 1024
$masterBmp.Save((Join-Path $appIconDir "Icon-1024.png"), [System.Drawing.Imaging.ImageFormat]::Png)

foreach ($spec in $iconSpecs) {
    if ($spec.size -eq 1024) { continue }
    $targetSize = [int]$spec.size
    $scaled = New-Object System.Drawing.Bitmap($targetSize, $targetSize, [System.Drawing.Imaging.PixelFormat]::Format24bppRgb)
    $sg = [System.Drawing.Graphics]::FromImage($scaled)
    $sg.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::HighQuality
    $sg.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
    $sg.PixelOffsetMode = [System.Drawing.Drawing2D.PixelOffsetMode]::HighQuality
    $sg.DrawImage($masterBmp, 0, 0, $targetSize, $targetSize)
    $sg.Dispose()
    $scaled.Save((Join-Path $appIconDir $spec.file), [System.Drawing.Imaging.ImageFormat]::Png)
    $scaled.Dispose()
}

# BridgeLogo imageset (240x240 @2x, 360x360 @3x)
foreach ($logoSpec in @(
    @{ file = "BridgeLogo@2x.png"; size = 240 },
    @{ file = "BridgeLogo@3x.png"; size = 360 }
)) {
    $sz = [int]$logoSpec.size
    $lbmp = New-Object System.Drawing.Bitmap($sz, $sz, [System.Drawing.Imaging.PixelFormat]::Format24bppRgb)
    $lg = [System.Drawing.Graphics]::FromImage($lbmp)
    $lg.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::HighQuality
    $lg.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
    $lg.PixelOffsetMode = [System.Drawing.Drawing2D.PixelOffsetMode]::HighQuality
    $lg.DrawImage($masterBmp, 0, 0, $sz, $sz)
    $lg.Dispose()
    $lbmp.Save((Join-Path $bridgeLogoDir $logoSpec.file), [System.Drawing.Imaging.ImageFormat]::Png)
    $lbmp.Dispose()
}
$masterBmp.Dispose()

# Assets.xcassets/Contents.json
$rootContents = @'
{
  "info" : {
    "author" : "xcode",
    "version" : 1
  }
}
'@
[System.IO.File]::WriteAllText((Join-Path $assetsDir "Contents.json"), $rootContents, [System.Text.UTF8Encoding]::new($false))

# AppIcon.appiconset/Contents.json
$imagesJson = @()
foreach ($spec in $iconSpecs) {
    $imagesJson += [ordered]@{
        filename = $spec.file
        idiom    = $spec.idiom
        scale    = $spec.scale
        size     = $spec.pt
    }
}
$appIconJson = ([ordered]@{
    images = $imagesJson
    info   = [ordered]@{ author = "xcode"; version = 1 }
} | ConvertTo-Json -Depth 4)
[System.IO.File]::WriteAllText((Join-Path $appIconDir "Contents.json"), $appIconJson, [System.Text.UTF8Encoding]::new($false))

# BridgeLogo.imageset/Contents.json
$bridgeLogoJson = @'
{
  "images" : [
    {
      "filename" : "BridgeLogo@2x.png",
      "idiom" : "universal",
      "scale" : "2x"
    },
    {
      "filename" : "BridgeLogo@3x.png",
      "idiom" : "universal",
      "scale" : "3x"
    }
  ],
  "info" : {
    "author" : "xcode",
    "version" : 1
  }
}
'@
[System.IO.File]::WriteAllText((Join-Path $bridgeLogoDir "Contents.json"), $bridgeLogoJson, [System.Text.UTF8Encoding]::new($false))

Write-Host "Da tao bo AppIcon + BridgeLogo tai $assetsDir" -ForegroundColor Green
