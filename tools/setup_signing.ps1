# Crea la clave de firma fija del Hub y la carga como secrets de GitHub Actions.
# Se corre UNA sola vez, en la PC principal. La contraseña se genera al azar y
# queda sólo en tu carpeta de usuario y en los secrets del repo: no se imprime.
#
# Uso:  powershell -ExecutionPolicy Bypass -File tools\setup_signing.ps1

$ErrorActionPreference = 'Stop'

$repo    = 'XaviGere/HubMobile'
$alias   = 'hub'
$dir     = Join-Path $env:USERPROFILE '.hubmobile-signing'
$jks     = Join-Path $dir 'hub-release.jks'
$pwdFile = Join-Path $dir 'password.txt'
$keytool = 'C:\Program Files\Android\Android Studio\jbr\bin\keytool.exe'
$gh      = 'C:\Program Files\GitHub CLI\gh.exe'

foreach ($tool in @($keytool, $gh)) {
    if (-not (Test-Path $tool)) { throw "No encuentro $tool" }
}
if (Test-Path $jks) {
    throw "Ya existe $jks. No la piso: si la reemplazás, el celu no va a aceptar las próximas actualizaciones."
}

New-Item -ItemType Directory -Force $dir | Out-Null

# Contraseña aleatoria de 32 caracteres alfanuméricos.
$chars = [char[]]'ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789'
$bytes = New-Object byte[] 32
[System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($bytes)
$password = -join ($bytes | ForEach-Object { $chars[$_ % $chars.Length] })

& $keytool -genkeypair -v -keystore $jks -storetype PKCS12 -alias $alias `
    -keyalg RSA -keysize 4096 -validity 10000 `
    -storepass $password -keypass $password `
    -dname 'CN=Modular Hub, O=HubMobile, C=AR' | Out-Null
if ($LASTEXITCODE -ne 0) { throw 'keytool falló' }

Set-Content -Path $pwdFile -Value $password -Encoding ascii -NoNewline

$b64 = [Convert]::ToBase64String([IO.File]::ReadAllBytes($jks))
$b64      | & $gh secret set HUB_KEYSTORE_B64      -R $repo
$password | & $gh secret set HUB_KEYSTORE_PASSWORD -R $repo
$alias    | & $gh secret set HUB_KEY_ALIAS         -R $repo
$password | & $gh secret set HUB_KEY_PASSWORD      -R $repo
if ($LASTEXITCODE -ne 0) { throw 'gh secret set falló (¿gh auth login?)' }

Write-Host ''
Write-Host "Listo. Clave en $dir (hacé un backup de esa carpeta: si se pierde, no hay más actualizaciones sin reinstalar)."
Write-Host 'Secrets cargados en GitHub: HUB_KEYSTORE_B64, HUB_KEYSTORE_PASSWORD, HUB_KEY_ALIAS, HUB_KEY_PASSWORD.'
