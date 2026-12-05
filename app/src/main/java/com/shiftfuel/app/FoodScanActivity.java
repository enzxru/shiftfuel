package com.shiftfuel.app;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageCapture;
import androidx.camera.core.ImageCaptureException;
import androidx.camera.core.ImageProxy;
import androidx.camera.core.Preview;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.view.PreviewView;
import androidx.core.content.ContextCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import com.google.mlkit.vision.barcode.BarcodeScanner;
import com.google.mlkit.vision.barcode.BarcodeScannerOptions;
import com.google.mlkit.vision.barcode.BarcodeScanning;
import com.google.mlkit.vision.barcode.common.Barcode;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.label.ImageLabel;
import com.google.mlkit.vision.label.ImageLabeler;
import com.google.mlkit.vision.label.ImageLabeling;
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Camera for a package barcode or a plate photo. The plate picture stays on the phone.
 */
public class FoodScanActivity extends AppCompatActivity {

    static final String EXTRA_MODE = "mode";
    static final String EXTRA_RESULT = "result";

    private static final Set<String> NOT_FOOD = new HashSet<>();

    static {
        String[] skipped = {
                "person", "human", "man", "woman", "boy", "girl", "face", "hand", "finger",
                "skin", "clothing", "shirt", "pants", "furniture", "table", "chair", "room",
                "indoor", "kitchen", "countertop", "counter", "floor", "wall", "ceiling",
                "window", "tableware", "dishware", "plate", "bowl", "cup", "mug", "glass",
                "bottle", "drinkware", "spoon", "fork", "knife", "napkin", "tray", "platter",
                "cuisine", "food", "dish", "meal", "ingredient", "recipe", "breakfast",
                "lunch", "dinner", "supper", "snack", "produce"
        };
        for (String word : skipped) {
            NOT_FOOD.add(word);
        }
    }

    private final AtomicBoolean finished = new AtomicBoolean(false);
    private final ExecutorService cameraExecutor = Executors.newSingleThreadExecutor();
    private ActivityResultLauncher<String> cameraPermission;
    private PreviewView previewView;
    private TextView hint;
    private Button shutter;
    private boolean plateMode;
    private ProcessCameraProvider cameraProvider;
    private ImageCapture imageCapture;
    private BarcodeScanner barcodeScanner;
    private ImageLabeler imageLabeler;
    private MealLogDb db;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);
        WindowInsetsControllerCompat bars = WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        bars.setAppearanceLightStatusBars(false);
        bars.setAppearanceLightNavigationBars(false);
        plateMode = "plate".equals(getIntent().getStringExtra(EXTRA_MODE));
        db = new MealLogDb(this);
        cameraPermission = registerForActivityResult(
                new ActivityResultContracts.RequestPermission(),
                granted -> {
                    if (granted) {
                        startCamera();
                    } else {
                        finishWith(false, "Camera permission is needed to scan. The meal guide still works.");
                    }
                }
        );
        buildUi();
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED) {
            startCamera();
        } else {
            cameraPermission.launch(Manifest.permission.CAMERA);
        }
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        previewView = new PreviewView(this);
        root.addView(previewView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
        ));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.VERTICAL);
        bar.setBackgroundColor(0xCC101012);
        int pad = dp(16);
        bar.setPadding(pad, pad, pad, pad + dp(12));
        hint = new TextView(this);
        hint.setTextColor(Color.WHITE);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        hint.setText(plateMode
                ? "Fill the frame with the plate, then take the photo. ShiftFuel suggests foods for you to confirm. The photo stays on this phone."
                : "Point at the barcode. The package is looked up, then saved on this phone.");
        bar.addView(hint);

        if (plateMode) {
            shutter = new Button(this);
            shutter.setText("Take photo");
            shutter.setTextColor(Color.parseColor("#0a0a0b"));
            shutter.setBackgroundColor(Color.parseColor("#f97316"));
            shutter.setOnClickListener(v -> capturePlate());
            LinearLayout.LayoutParams shutterParams = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(48)
            );
            shutterParams.topMargin = dp(12);
            bar.addView(shutter, shutterParams);
        }

        Button cancel = new Button(this);
        cancel.setText("Cancel");
        cancel.setTextColor(Color.WHITE);
        cancel.setBackgroundColor(Color.TRANSPARENT);
        cancel.setOnClickListener(v -> {
            setResult(RESULT_CANCELED);
            finish();
        });
        bar.addView(cancel);

        FrameLayout.LayoutParams barParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
        );
        root.addView(bar, barParams);
        setContentView(root);
    }

    private void startCamera() {
        ProcessCameraProvider.getInstance(this).addListener(() -> {
            try {
                cameraProvider = ProcessCameraProvider.getInstance(this).get();
                bindCamera();
            } catch (Exception ex) {
                finishWith(false, "The camera could not open.");
            }
        }, ContextCompat.getMainExecutor(this));
    }

    private void bindCamera() {
        if (cameraProvider == null || finished.get()) {
            return;
        }
        Preview preview = new Preview.Builder().build();
        preview.setSurfaceProvider(previewView.getSurfaceProvider());
        CameraSelector selector = CameraSelector.DEFAULT_BACK_CAMERA;
        cameraProvider.unbindAll();
        if (plateMode) {
            imageCapture = new ImageCapture.Builder().build();
            imageLabeler = ImageLabeling.getClient(
                    new ImageLabelerOptions.Builder().setConfidenceThreshold(0.6f).build()
            );
            cameraProvider.bindToLifecycle(this, selector, preview, imageCapture);
        } else {
            barcodeScanner = BarcodeScanning.getClient(new BarcodeScannerOptions.Builder()
                    .setBarcodeFormats(
                            Barcode.FORMAT_EAN_13,
                            Barcode.FORMAT_EAN_8,
                            Barcode.FORMAT_UPC_A,
                            Barcode.FORMAT_UPC_E
                    )
                    .build());
            ImageAnalysis analysis = new ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build();
            analysis.setAnalyzer(cameraExecutor, this::analyzeBarcode);
            cameraProvider.bindToLifecycle(this, selector, preview, analysis);
        }
    }

    private void analyzeBarcode(@NonNull ImageProxy imageProxy) {
        if (finished.get() || imageProxy.getImage() == null || barcodeScanner == null) {
            imageProxy.close();
            return;
        }
        InputImage image = InputImage.fromMediaImage(
                imageProxy.getImage(),
                imageProxy.getImageInfo().getRotationDegrees()
        );
        barcodeScanner.process(image)
                .addOnSuccessListener(codes -> {
                    for (Barcode code : codes) {
                        String raw = code.getRawValue();
                        if (raw != null && raw.matches("\\d{6,14}") && finished.compareAndSet(false, true)) {
                            runOnUiThread(() -> {
                                if (cameraProvider != null) {
                                    cameraProvider.unbindAll();
                                }
                                hint.setText("Looking up that barcode…");
                            });
                            cameraExecutor.execute(() -> finishBarcode(raw));
                            break;
                        }
                    }
                })
                .addOnCompleteListener(task -> imageProxy.close());
    }

    private void finishBarcode(String code) {
        JSONObject food = FoodLookup.lookupBarcode(db, code);
        if (food == null) {
            finishWith(false, "No nutrition for that barcode. Search the catalog or add it as your own food.");
            return;
        }
        JSONArray foods = new JSONArray();
        foods.put(food);
        finishWithFoods("barcode", new JSONArray(), foods, null);
    }

    private void capturePlate() {
        if (imageCapture == null || finished.get()) {
            return;
        }
        shutter.setEnabled(false);
        hint.setText("Looking at the plate…");
        imageCapture.takePicture(cameraExecutor, new ImageCapture.OnImageCapturedCallback() {
            @Override
            public void onCaptureSuccess(@NonNull ImageProxy image) {
                if (image.getImage() == null || imageLabeler == null) {
                    image.close();
                    finishWith(false, "Could not read that photo.");
                    return;
                }
                InputImage input = InputImage.fromMediaImage(
                        image.getImage(),
                        image.getImageInfo().getRotationDegrees()
                );
                imageLabeler.process(input)
                        .addOnSuccessListener(labels -> {
                            image.close();
                            cameraExecutor.execute(() -> suggestPlate(labels));
                        })
                        .addOnFailureListener(error -> {
                            image.close();
                            finishWith(false, "Could not read that photo.");
                        });
            }

            @Override
            public void onError(@NonNull ImageCaptureException exception) {
                finishWith(false, "Could not take that photo.");
            }
        });
    }

    private void suggestPlate(java.util.List<ImageLabel> labels) {
        JSONArray names = new JSONArray();
        for (ImageLabel label : labels) {
            String text = label.getText() == null ? "" : label.getText().trim();
            String key = text.toLowerCase(Locale.US);
            if (text.length() < 3 || NOT_FOOD.contains(key) || names.length() >= 5) {
                continue;
            }
            names.put(text);
        }
        if (names.length() == 0) {
            finishWith(false, "Couldn't tell what's on the plate. Move closer and try again, or search by name.");
            return;
        }
        JSONArray foods = FoodLookup.matchLabels(db, names);
        String error = foods.length() == 0
                ? "The camera saw " + join(names) + ", but none of those are in the catalog yet. Search for one of them."
                : null;
        finishWithFoods("plate", names, foods, error);
    }

    private static String join(JSONArray names) {
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < names.length(); i++) {
            if (builder.length() > 0) {
                builder.append(", ");
            }
            builder.append(names.optString(i));
        }
        return builder.toString();
    }

    private void finishBarcodeOnMain(String json) {
        runOnUiThread(() -> deliver(json));
    }

    private void finishWithFoods(String kind, JSONArray labels, JSONArray foods, String error) {
        JSONObject result = new JSONObject();
        try {
            result.put("ok", true);
            result.put("kind", kind);
            result.put("labels", labels);
            result.put("foods", foods);
            if (error != null) {
                result.put("error", error);
            }
        } catch (org.json.JSONException ex) {
            finishWith(false, "Could not read that scan.");
            return;
        }
        finishBarcodeOnMain(result.toString());
    }

    private void finishWith(boolean ok, String message) {
        JSONObject result = new JSONObject();
        try {
            result.put("ok", ok);
            result.put("error", message);
        } catch (org.json.JSONException ex) {
            finishBarcodeOnMain("{\"ok\":false,\"error\":\"Scan failed.\"}");
            return;
        }
        finishBarcodeOnMain(result.toString());
    }

    private void deliver(String json) {
        if (isFinishing()) {
            return;
        }
        finished.set(true);
        Intent data = new Intent();
        data.putExtra(EXTRA_RESULT, json);
        setResult(RESULT_OK, data);
        finish();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (cameraProvider != null) {
            cameraProvider.unbindAll();
        }
        if (barcodeScanner != null) {
            barcodeScanner.close();
        }
        if (imageLabeler != null) {
            imageLabeler.close();
        }
        cameraExecutor.shutdown();
    }
}
