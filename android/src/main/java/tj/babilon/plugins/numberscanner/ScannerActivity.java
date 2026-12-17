package tj.babilon.plugins.numberscanner;

import android.Manifest;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.util.Size;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;
import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.Preview;
import androidx.camera.core.resolutionselector.ResolutionSelector;
import androidx.camera.core.resolutionselector.ResolutionStrategy;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.view.PreviewView;
import androidx.core.content.ContextCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

public class ScannerActivity extends AppCompatActivity {

    public static final String EXTRA_PATTERN = "pattern";
    public static final String EXTRA_HINT = "hint";
    public static final String EXTRA_GALLERY = "gallery";
    public static final String EXTRA_VALUE = "value";
    public static final String EXTRA_ERROR_CODE = "errorCode";
    public static final String EXTRA_ERROR_MESSAGE = "errorMessage";

    public static final String ERROR_PERMISSION = "permission_denied";
    public static final String ERROR_CAMERA = "camera_error";
    public static final String ERROR_OCR = "ocr_error";

    private static final String TAG = "BmNumberScanner";
    // Higher than CameraX's 640x480 default so small digits get enough pixels for ML Kit.
    private static final Size ANALYSIS_SIZE = new Size(1280, 720);
    // Consecutive ML Kit failures on camera frames before giving up.
    private static final int MAX_OCR_FAILURES = 10;

    private final AtomicBoolean done = new AtomicBoolean(false);
    private ExecutorService executor;
    private TextRecognizer recognizer;
    private Pattern pattern;
    private PreviewView previewView;
    private ProcessCameraProvider cameraProvider;
    private int ocrFailures = 0;

    private final ActivityResultLauncher<String> permissionLauncher = registerForActivityResult(
        new ActivityResultContracts.RequestPermission(),
        granted -> {
            if (granted) startCamera();
            else fail(ERROR_PERMISSION, "Camera permission denied", null);
        }
    );

    private final ActivityResultLauncher<String> galleryLauncher = registerForActivityResult(
        new ActivityResultContracts.GetContent(),
        this::recognizeFromGallery
    );

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        setContentView(R.layout.bm_scanner_activity);

        Intent in = getIntent();
        try {
            pattern = Pattern.compile(in.getStringExtra(EXTRA_PATTERN));
        } catch (PatternSyntaxException | NullPointerException e) {
            pattern = Pattern.compile("\\d{6,}");
        }
        ((TextView) findViewById(R.id.bmHint)).setText(in.getStringExtra(EXTRA_HINT));
        ((TextView) findViewById(R.id.bmGallery)).setText(in.getStringExtra(EXTRA_GALLERY));

        View back = findViewById(R.id.bmBack);
        ViewCompat.setOnApplyWindowInsetsListener(back, (v, insets) -> {
            int top = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top;
            ((FrameLayout.LayoutParams) v.getLayoutParams()).topMargin = top + dp(12);
            v.requestLayout();
            return insets;
        });
        back.setOnClickListener(v -> cancel());
        findViewById(R.id.bmGallery).setOnClickListener(v -> galleryLauncher.launch("image/*"));

        getOnBackPressedDispatcher().addCallback(
            this,
            new OnBackPressedCallback(true) {
                @Override
                public void handleOnBackPressed() {
                    cancel();
                }
            }
        );

        previewView = findViewById(R.id.bmPreview);
        // TextureView-based preview: SurfaceView renders black on some Xiaomi / Honor / Huawei devices.
        previewView.setImplementationMode(PreviewView.ImplementationMode.COMPATIBLE);
        executor = Executors.newSingleThreadExecutor();
        recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS);
        permissionLauncher.launch(Manifest.permission.CAMERA);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    @androidx.camera.core.ExperimentalGetImage
    private void startCamera() {
        ListenableFuture<ProcessCameraProvider> future = ProcessCameraProvider.getInstance(this);
        future.addListener(
            () -> {
                try {
                    ProcessCameraProvider provider = future.get();
                    if (done.get() || isFinishing() || isDestroyed()) return;
                    cameraProvider = provider;

                    CameraSelector selector = CameraSelector.DEFAULT_BACK_CAMERA;
                    if (!provider.hasCamera(selector)) {
                        fail(ERROR_CAMERA, "No back camera available", null);
                        return;
                    }

                    Preview preview = new Preview.Builder().build();
                    preview.setSurfaceProvider(previewView.getSurfaceProvider());

                    ResolutionSelector resolution = new ResolutionSelector.Builder()
                        .setResolutionStrategy(
                            new ResolutionStrategy(
                                ANALYSIS_SIZE,
                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                            )
                        )
                        .build();

                    ImageAnalysis analysis = new ImageAnalysis.Builder()
                        .setResolutionSelector(resolution)
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build();
                    analysis.setAnalyzer(executor, proxy -> {
                        if (done.get() || proxy.getImage() == null) {
                            proxy.close();
                            return;
                        }
                        InputImage image;
                        try {
                            image = InputImage.fromMediaImage(
                                proxy.getImage(),
                                proxy.getImageInfo().getRotationDegrees()
                            );
                        } catch (Exception e) {
                            Log.w(TAG, "Cannot convert camera frame", e);
                            proxy.close();
                            return;
                        }
                        recognizer
                            .process(image)
                            .addOnSuccessListener(text -> {
                                ocrFailures = 0;
                                String v = findNumber(text);
                                if (v != null) finishWith(v);
                            })
                            .addOnFailureListener(e -> {
                                Log.w(TAG, "Text recognition failed", e);
                                if (++ocrFailures >= MAX_OCR_FAILURES) {
                                    fail(ERROR_OCR, "Text recognition failed: " + e.getMessage(), e);
                                }
                            })
                            .addOnCompleteListener(t -> proxy.close());
                    });

                    provider.unbindAll();
                    // Bound to this activity: CameraX closes the camera on onStop (app minimized,
                    // another screen on top) and reopens it on onStart.
                    provider.bindToLifecycle(this, selector, preview, analysis);
                } catch (Exception e) {
                    fail(ERROR_CAMERA, "Cannot start camera: " + e.getMessage(), e);
                }
            },
            ContextCompat.getMainExecutor(this)
        );
    }

    private void recognizeFromGallery(Uri uri) {
        if (uri == null) return;
        try {
            recognizer
                .process(InputImage.fromFilePath(this, uri))
                .addOnSuccessListener(text -> {
                    String v = findNumber(text);
                    if (v != null) finishWith(v);
                    else Toast.makeText(this, "Номер не найден", Toast.LENGTH_SHORT).show();
                })
                .addOnFailureListener(e -> {
                    Log.w(TAG, "Gallery text recognition failed", e);
                    Toast.makeText(this, "Не удалось прочитать изображение", Toast.LENGTH_SHORT).show();
                });
        } catch (Exception e) {
            Log.w(TAG, "Cannot open gallery image", e);
            Toast.makeText(this, "Не удалось открыть изображение", Toast.LENGTH_SHORT).show();
        }
    }

    private String findNumber(Text text) {
        for (Text.TextBlock block : text.getTextBlocks()) {
            for (Text.Line line : block.getLines()) {
                String cleaned = line.getText().replaceAll("[\\s-]", "");
                Matcher m = pattern.matcher(cleaned);
                if (m.find()) return m.group();
            }
        }
        return null;
    }

    private void finishWith(String value) {
        if (!done.compareAndSet(false, true)) return;
        setResult(RESULT_OK, new Intent().putExtra(EXTRA_VALUE, value));
        releaseCamera();
        finish();
    }

    private void fail(String code, String message, Throwable cause) {
        if (!done.compareAndSet(false, true)) return;
        Log.e(TAG, code + ": " + message, cause);
        setResult(
            RESULT_CANCELED,
            new Intent().putExtra(EXTRA_ERROR_CODE, code).putExtra(EXTRA_ERROR_MESSAGE, message)
        );
        releaseCamera();
        finish();
    }

    private void cancel() {
        if (!done.compareAndSet(false, true)) return;
        setResult(RESULT_CANCELED);
        releaseCamera();
        finish();
    }

    // Frees the camera right away instead of waiting for the closing animation and onDestroy.
    private void releaseCamera() {
        if (cameraProvider != null) {
            cameraProvider.unbindAll();
            cameraProvider = null;
        }
    }

    @Override
    protected void onDestroy() {
        releaseCamera();
        super.onDestroy();
        if (recognizer != null) recognizer.close();
        if (executor != null) executor.shutdown();
    }
}
