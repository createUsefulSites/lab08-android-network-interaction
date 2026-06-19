package ru.vuz.lab08networking;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.LruCache;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.android.volley.DefaultRetryPolicy;
import com.android.volley.NoConnectionError;
import com.android.volley.Request;
import com.android.volley.RequestQueue;
import com.android.volley.TimeoutError;
import com.android.volley.VolleyError;
import com.android.volley.toolbox.ImageRequest;
import com.android.volley.toolbox.JsonArrayRequest;
import com.android.volley.toolbox.Volley;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import okhttp3.OkHttpClient;
import okhttp3.Response;

public class MainActivity extends AppCompatActivity {
    private static final String TAG = "Lab08Networking";
    private static final String CAT_SEARCH_URL = "https://api.thecatapi.com/v1/images/search";

    private final List<CatPhoto> catHistory = new ArrayList<>();
    private final ExecutorService networkExecutor = Executors.newSingleThreadExecutor();
    private final OkHttpClient okHttpClient = new OkHttpClient();

    private ImageView catImageView;
    private TextView catInfoTextView;
    private TextView statusTextView;
    private TextView cacheStatusTextView;
    private TextView comparisonTextView;
    private Button prevButton;
    private Button nextButton;
    private Button compareButton;

    private RequestQueue queue;
    private LruCache<String, Bitmap> memoryCache;
    private int cachedBitmapCount;
    private int currentIndex = -1;
    private boolean isLoading;
    private boolean isComparing;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        catImageView = findViewById(R.id.cat_image_view);
        catInfoTextView = findViewById(R.id.cat_info_text_view);
        statusTextView = findViewById(R.id.status_text_view);
        cacheStatusTextView = findViewById(R.id.cache_status_text_view);
        comparisonTextView = findViewById(R.id.comparison_text_view);
        prevButton = findViewById(R.id.button_prev);
        nextButton = findViewById(R.id.button_next);
        compareButton = findViewById(R.id.button_compare);
        Button clearCacheButton = findViewById(R.id.button_clear_cache);

        queue = Volley.newRequestQueue(this);
        initMemoryCache();

        prevButton.setOnClickListener(view -> getPrevCat());
        nextButton.setOnClickListener(view -> getNextCat());
        compareButton.setOnClickListener(view -> runNetworkComparison());
        clearCacheButton.setOnClickListener(view -> clearMemoryCache());

        statusTextView.setText(R.string.status_waiting);
        comparisonTextView.setText(R.string.comparison_waiting);
        updateCacheStatus();
        updateButtons();
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (catHistory.isEmpty() && !isLoading) {
            getNextCat();
        }
    }

    @Override
    protected void onDestroy() {
        queue.cancelAll(TAG);
        networkExecutor.shutdownNow();
        super.onDestroy();
    }

    private void initMemoryCache() {
        final int maxMemory = (int) (Runtime.getRuntime().maxMemory() / 1024);
        final int cacheSize = maxMemory / 8;
        memoryCache = new LruCache<String, Bitmap>(cacheSize) {
            @Override
            protected int sizeOf(String key, Bitmap bitmap) {
                return bitmap.getByteCount() / 1024;
            }

            @Override
            protected void entryRemoved(
                    boolean evicted,
                    String key,
                    Bitmap oldValue,
                    Bitmap newValue
            ) {
                if (newValue == null && cachedBitmapCount > 0) {
                    cachedBitmapCount--;
                }
            }
        };
    }

    private void getNextCat() {
        if (isLoading) {
            return;
        }

        if (currentIndex + 1 < catHistory.size()) {
            showCatFromHistory(currentIndex + 1);
            return;
        }

        isLoading = true;
        updateButtons();
        statusTextView.setText(R.string.status_loading_metadata);

        JsonArrayRequest request = new JsonArrayRequest(
                Request.Method.GET,
                CAT_SEARCH_URL,
                null,
                response -> {
                    try {
                        JSONObject catObject = response.getJSONObject(0);
                        CatPhoto photo = new CatPhoto(
                                catObject.getString("id"),
                                catObject.getString("url"),
                                catObject.optInt("width", 0),
                                catObject.optInt("height", 0)
                        );
                        catHistory.add(photo);
                        currentIndex = catHistory.size() - 1;
                        updateCatInfo(photo, getString(R.string.source_network));
                        displayCatImage(photo.url, photo.id);
                    } catch (JSONException exception) {
                        handleApiParseError();
                    }
                },
                this::handleVolleyError
        );
        request.setRetryPolicy(new DefaultRetryPolicy(
                8000,
                1,
                DefaultRetryPolicy.DEFAULT_BACKOFF_MULT
        ));
        request.setTag(TAG);
        queue.add(request);
    }

    private void getPrevCat() {
        if (isLoading) {
            return;
        }
        if (currentIndex <= 0) {
            statusTextView.setText(R.string.status_no_previous);
            return;
        }
        showCatFromHistory(currentIndex - 1);
    }

    private void showCatFromHistory(int index) {
        if (index < 0 || index >= catHistory.size()) {
            return;
        }

        currentIndex = index;
        CatPhoto photo = catHistory.get(currentIndex);
        Bitmap cached = getBitmapFromMemCache(photo.id);
        if (cached != null) {
            catImageView.setImageBitmap(cached);
            updateCatInfo(photo, getString(R.string.source_cache));
            statusTextView.setText(R.string.status_cached);
            updateCacheStatus();
            updateButtons();
        } else {
            isLoading = true;
            updateButtons();
            updateCatInfo(photo, getString(R.string.source_network));
            displayCatImage(photo.url, photo.id);
        }
    }

    private void displayCatImage(String catUrl, final String id) {
        statusTextView.setText(R.string.status_loading_image);
        long startedAt = SystemClock.elapsedRealtime();
        ImageRequest imageRequest = new ImageRequest(
                catUrl,
                bitmap -> {
                    Bitmap preparedBitmap = compressCatImage(bitmap);
                    catImageView.setImageBitmap(preparedBitmap);
                    addBitmapToMemoryCache(id, preparedBitmap);

                    isLoading = false;
                    long elapsedMs = SystemClock.elapsedRealtime() - startedAt;
                    statusTextView.setText(getString(R.string.status_loaded, elapsedMs));
                    updateCacheStatus();
                    updateButtons();
                },
                0,
                0,
                ImageView.ScaleType.CENTER_CROP,
                Bitmap.Config.RGB_565,
                this::handleVolleyError
        );
        imageRequest.setRetryPolicy(new DefaultRetryPolicy(
                10000,
                1,
                DefaultRetryPolicy.DEFAULT_BACKOFF_MULT
        ));
        imageRequest.setTag(TAG);
        queue.add(imageRequest);
    }

    public void addBitmapToMemoryCache(String key, Bitmap bitmap) {
        if (getBitmapFromMemCache(key) == null) {
            memoryCache.put(key, bitmap);
            cachedBitmapCount++;
        }
    }

    public Bitmap getBitmapFromMemCache(String key) {
        return memoryCache.get(key);
    }

    private Bitmap compressCatImage(Bitmap originalBitmap) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        int byteCountInMb = originalBitmap.getByteCount() / 1024 / 1024;
        int quality;

        if (byteCountInMb < 2) {
            quality = 80;
        } else if (byteCountInMb < 3) {
            quality = 70;
        } else if (byteCountInMb < 4) {
            quality = 40;
        } else {
            quality = 30;
        }

        originalBitmap.compress(Bitmap.CompressFormat.JPEG, quality, output);
        Bitmap decoded = BitmapFactory.decodeStream(
                new ByteArrayInputStream(output.toByteArray())
        );
        return decoded == null ? originalBitmap : decoded;
    }

    private void clearMemoryCache() {
        memoryCache.evictAll();
        cachedBitmapCount = 0;
        queue.getCache().clear();
        statusTextView.setText(R.string.status_cache_cleared);
        updateCacheStatus();
    }

    private void runNetworkComparison() {
        if (isComparing) {
            return;
        }

        isComparing = true;
        compareButton.setEnabled(false);
        comparisonTextView.setText(R.string.comparison_running);

        long startedAt = SystemClock.elapsedRealtime();
        JsonArrayRequest volleyRequest = new JsonArrayRequest(
                Request.Method.GET,
                CAT_SEARCH_URL,
                null,
                response -> {
                    long volleyMs = SystemClock.elapsedRealtime() - startedAt;
                    int volleyBytes = response.toString().getBytes(StandardCharsets.UTF_8).length;
                    measureOkHttpRequest(volleyMs, volleyBytes);
                },
                error -> measureOkHttpRequest(-1, 0)
        );
        volleyRequest.setTag(TAG);
        queue.add(volleyRequest);
    }

    private void measureOkHttpRequest(long volleyMs, int volleyBytes) {
        networkExecutor.execute(() -> {
            long startedAt = SystemClock.elapsedRealtime();
            long okHttpMs = -1;
            int okHttpBytes = 0;

            okhttp3.Request request = new okhttp3.Request.Builder()
                    .url(CAT_SEARCH_URL)
                    .header("Accept", "application/json")
                    .build();

            try (Response response = okHttpClient.newCall(request).execute()) {
                if (response.body() != null) {
                    String body = response.body().string();
                    okHttpBytes = body.getBytes(StandardCharsets.UTF_8).length;
                }
                okHttpMs = SystemClock.elapsedRealtime() - startedAt;
            } catch (Exception ignored) {
                okHttpMs = -1;
            }

            long finalOkHttpMs = okHttpMs;
            int finalOkHttpBytes = okHttpBytes;
            runOnUiThread(() -> showComparisonResult(
                    volleyMs,
                    volleyBytes,
                    finalOkHttpMs,
                    finalOkHttpBytes
            ));
        });
    }

    private void showComparisonResult(
            long volleyMs,
            int volleyBytes,
            long okHttpMs,
            int okHttpBytes
    ) {
        String volleyResult = volleyMs >= 0
                ? getString(R.string.measurement_result, volleyMs, volleyBytes)
                : getString(R.string.measurement_failed);
        String okHttpResult = okHttpMs >= 0
                ? getString(R.string.measurement_result, okHttpMs, okHttpBytes)
                : getString(R.string.measurement_failed);
        String conclusion = buildComparisonConclusion(volleyMs, okHttpMs);

        comparisonTextView.setText(getString(
                R.string.comparison_template,
                volleyResult,
                okHttpResult,
                conclusion
        ));
        isComparing = false;
        compareButton.setEnabled(true);
    }

    private String buildComparisonConclusion(long volleyMs, long okHttpMs) {
        if (volleyMs < 0 || okHttpMs < 0) {
            return getString(R.string.comparison_conclusion_equal);
        }
        long diff = Math.abs(volleyMs - okHttpMs);
        long tolerance = Math.max(30, Math.round(Math.min(volleyMs, okHttpMs) * 0.15f));
        if (diff <= tolerance) {
            return getString(R.string.comparison_conclusion_equal);
        }
        return okHttpMs < volleyMs
                ? getString(R.string.comparison_conclusion_okhttp)
                : getString(R.string.comparison_conclusion_volley);
    }

    private void updateCatInfo(CatPhoto photo, String source) {
        catInfoTextView.setText(getString(
                R.string.cat_info_template,
                photo.id,
                photo.url,
                photo.width,
                photo.height,
                source
        ));
    }

    private void updateCacheStatus() {
        if (catHistory.isEmpty()) {
            cacheStatusTextView.setText(R.string.cache_empty);
            return;
        }
        cacheStatusTextView.setText(String.format(
                Locale.getDefault(),
                getString(R.string.cache_template),
                catHistory.size(),
                currentIndex + 1,
                cachedBitmapCount
        ));
    }

    private void updateButtons() {
        prevButton.setEnabled(!isLoading && currentIndex > 0);
        nextButton.setEnabled(!isLoading);
        compareButton.setEnabled(!isComparing);
    }

    private void handleVolleyError(VolleyError error) {
        isLoading = false;
        updateButtons();

        String message;
        if (error instanceof NoConnectionError) {
            message = getString(R.string.error_no_connection);
        } else if (error instanceof TimeoutError) {
            message = getString(R.string.error_timeout);
        } else if (error.networkResponse != null) {
            message = getString(R.string.error_http, error.networkResponse.statusCode);
        } else {
            message = getString(R.string.error_unknown);
        }

        String fullMessage = getString(R.string.error_template, message);
        statusTextView.setText(fullMessage);
        Toast.makeText(this, fullMessage, Toast.LENGTH_SHORT).show();
    }

    private void handleApiParseError() {
        isLoading = false;
        updateButtons();
        String fullMessage = getString(R.string.error_template, getString(R.string.error_unknown));
        statusTextView.setText(fullMessage);
        Toast.makeText(this, fullMessage, Toast.LENGTH_SHORT).show();
    }

    private static final class CatPhoto {
        private final String id;
        private final String url;
        private final int width;
        private final int height;

        private CatPhoto(String id, String url, int width, int height) {
            this.id = id;
            this.url = url;
            this.width = width;
            this.height = height;
        }
    }
}
