"""Build independent hosts from the SDK archive, never from Gradle project dependencies.

Uses ignored build/ocr-consumer, the repository's Gradle wrapper and installed SDK.
Does not publish remotely or install an app. Run local Maven publication and
package_maven_release.py first. Gradle may resolve dependencies from Google/Maven Central.
"""
from pathlib import Path
import hashlib
import json
import re
import subprocess
import zipfile

from audit_release import NETWORK_PERMISSIONS, apk_permissions, has_onnx_telemetry

root = Path(__file__).resolve().parents[1]
version = re.search(r'allprojects\s*\{[^}]*version\s*=\s*"([^"]+)"', (root/'build.gradle.kts').read_text()).group(1)
archive = root/'release'/f'open-android-doc-scanner-{version}-sdk-maven.zip'
work = root/'build/ocr-consumer'
work.mkdir(parents=True, exist_ok=True)
with zipfile.ZipFile(archive) as z:
    # The SDK must fail resolution if a host requires a telemetry-enabled runtime.
    metadata = next(name for name in z.namelist()
                    if '/scanner-processing-opencv/' in name and name.endswith('.module'))
    variants = json.loads(z.read(metadata))['variants']
    runtime = [dep for variant in variants for dep in variant.get('dependencies', [])
               if dep['group'] == 'com.microsoft.onnxruntime' and dep['module'] == 'onnxruntime-android']
    model = root/'scanner-processing-opencv/src/main/assets/docquad/model-manifest.json'
    pinned = json.loads(model.read_text())['runtime']['dependency'].split(':')[-1]
    assert runtime and all(dep['version'].get('strictly') == pinned for dep in runtime), runtime
    for name in z.namelist():
        if not (work/name).resolve().is_relative_to(work.resolve()):
            raise ValueError('Unsafe archive member')
    z.extractall(work)
(work/'settings.gradle.kts').write_text('''pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositories { maven { url=uri("maven") }; google(); mavenCentral() } }
rootProject.name="independent-scanner-consumers"
include(":plain", ":ocr", ":online")
''')
(work/'build.gradle.kts').write_text('''plugins {
 id("com.android.application") version "8.13.2" apply false
 kotlin("android") version "2.2.20" apply false
 id("org.jetbrains.kotlin.plugin.compose") version "2.2.20" apply false
}
''')
(work/'gradle.properties').write_text('android.useAndroidX=true\norg.gradle.jvmargs=-Xmx2g\n')
if (root/'local.properties').exists():
    (work/'local.properties').write_bytes((root/'local.properties').read_bytes())
for flavor in ('plain', 'ocr', 'online'):
    module=work/flavor
    source=module/'src/main/java/example'
    source.mkdir(parents=True,exist_ok=True)
    # Only the online host declares its own network permissions.
    requested = sorted(NETWORK_PERMISSIONS) if flavor == 'online' else []
    declarations = ''.join(f'<uses-permission android:name="{name}" />' for name in requested)
    activity = ('<activity android:name="example.NativeSmoke" android:exported="true" />'
                if flavor == 'ocr' else '')
    (module/'src/main/AndroidManifest.xml').write_text(
        '<manifest xmlns:android="http://schemas.android.com/apk/res/android">' +
        declarations + '<application android:label="Scanner consumer">' + activity + '</application></manifest>')
    deps='implementation("dev.offlinescan:scanner-ui-compose:'+version+'"); implementation("dev.offlinescan:scanner-processing-opencv:'+version+'")'
    if flavor=='ocr': deps+='; implementation("dev.offlinescan:scanner-ocr-tesseract:'+version+'")'
    (module/'build.gradle.kts').write_text('''plugins { id("com.android.application"); kotlin("android"); id("org.jetbrains.kotlin.plugin.compose") }
android { namespace="example.'''+flavor+'''"; compileSdk=36
 buildFeatures { compose = true }
 defaultConfig { applicationId="example.scanner.'''+flavor+'''"; minSdk=26; targetSdk=36 }
 compileOptions { sourceCompatibility=JavaVersion.VERSION_17; targetCompatibility=JavaVersion.VERSION_17 }
 kotlinOptions { jvmTarget="17" }
 buildTypes.getByName("release") {
     isMinifyEnabled = true
     proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
 }
}
dependencies { '''+deps+' }\n')
    code='package example\nimport dev.offlinescan.core.*\nimport dev.offlinescan.processing.OpenCvProcessor\nclass Consumer { val processor = OpenCvProcessor(); val config = ScanConfig() }\n'
    # Compile a real call through the published Compose API in each independent app.
    code += '''
@androidx.compose.runtime.Composable
fun ScanScreen(directory: java.io.File, complete: (ScanResult) -> Unit) {
    dev.offlinescan.ui.ScannerFlow(outputDirectory = directory, onResult = complete)
}
'''
    if flavor=='ocr':
        code+='''class NativeSmoke : android.app.Activity() {
    override fun onCreate(state: android.os.Bundle?) {
        super.onCreate(state)
        val page = android.graphics.Bitmap.createBitmap(320, 320, android.graphics.Bitmap.Config.ARGB_8888)
        page.eraseColor(android.graphics.Color.WHITE)
        OpenCvProcessor().detectBitmap(page)
        dev.offlinescan.processing.LearnedDocumentDetector(this).use { it.detectBitmap(page) }
        val api = com.googlecode.tesseract.android.TessBaseAPI()
        try {
            check(api.version.isNotBlank())
            checkNotNull(com.googlecode.leptonica.android.ReadFile.readBitmap(page)).recycle()
        } finally {
            api.recycle()
            page.recycle()
        }
        android.util.Log.i("ScannerNativeSmoke", "Native smoke passed")
        finish()
    }
}
fun recognize(file: java.io.File, models: java.io.File): OcrPage =
 dev.offlinescan.ocr.TesseractTextRecognizer(models).recognize(file, "front",
 OcrConfig(languages=listOf("eng", "jpn"), layout=OcrLayout.SPARSE), NeverCancelled)
fun fields(file: java.io.File, models: java.io.File): List<OcrFieldResult> =
 dev.offlinescan.ocr.TesseractTextRecognizer(models).recognizeFields(file, "front", listOf(
 OcrFieldRequest("number", OcrConfig(languages=listOf("eng"), layout=OcrLayout.SINGLE_LINE,
 region=OcrRegion(0.1,0.1,0.8,0.3),characterWhitelist="0123456789",straightenLine=true))))
'''
    (source/'Consumer.kt').write_text(code)
subprocess.run([str(root/'gradlew'),'-p',str(work),':plain:assembleDebug',':ocr:assembleDebug',':online:assembleDebug',':ocr:assembleRelease','--max-workers=3','--console=plain'],check=True)
# Verify release shrinking kept the names looked up by native code.
mapping = (work/'ocr/build/outputs/mapping/release/mapping.txt').read_text()
for binding in ('ai.onnxruntime.OrtEnvironment', 'org.opencv.core.Mat',
                'com.googlecode.tesseract.android.TessBaseAPI', 'com.googlecode.leptonica.android.ReadFile'):
    assert f'{binding} -> {binding}:' in mapping, binding
assert ' -> onProgressValues' in mapping, 'Tesseract progress callback was renamed or removed'
report={'sdk_version':version,'archive_sha256':hashlib.sha256(archive.read_bytes()).hexdigest(),'consumers':{}}
for label in ('plain', 'ocr', 'online', 'ocr-release'):
    flavor = label.split('-')[0]
    apk = (work/'ocr/build/outputs/apk/release/ocr-release-unsigned.apk' if label == 'ocr-release'
           else work/flavor/f'build/outputs/apk/debug/{flavor}-debug.apk')
    with zipfile.ZipFile(apk) as z:
        manifest = z.read('AndroidManifest.xml')
        permissions = apk_permissions(manifest)
        expected = NETWORK_PERMISSIONS if flavor == 'online' else set()
        assert NETWORK_PERMISSIONS.intersection(permissions) == expected, (flavor, permissions)
        assert not has_onnx_telemetry(manifest), label
        names=z.namelist()
        native=[n for n in names if n.startswith('lib/') and n.endswith('.so')]
        ocr_libs=[n for n in native if n.endswith('/libtesseract.so')]
        assert bool(ocr_libs)==(flavor=='ocr'), (flavor,ocr_libs)
        assert not any(n.endswith('.traineddata') for n in names), 'Models must remain host-owned'
        report['consumers'][label]={'apk_sha256':hashlib.sha256(apk.read_bytes()).hexdigest(),'native_libraries':native,'models_bundled':False,'ocr_bundled':bool(ocr_libs),'permissions':permissions}
(root/'evidence/ocr-consumer-validation.json').write_text(json.dumps(report,indent=2)+'\n')
print('Plain, OCR and online hosts passed network, telemetry, native library and model checks.')
