package com.transloadit.android.sdk;

import android.content.Context;

import androidx.annotation.Nullable;

import com.transloadit.sdk.SignatureProvider;
import com.transloadit.sdk.exceptions.LocalOperationException;
import com.transloadit.sdk.exceptions.RequestException;
import com.transloadit.sdk.response.AssemblyResponse;

import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * Android-friendly extension of the core {@link com.transloadit.sdk.Transloadit} client.
 */
public class AndroidTransloadit extends com.transloadit.sdk.Transloadit {
    // Same rules as Transloadit#checkAssemblyUrl in the Java SDK, which is not accessible from this package.
    private static final Pattern ASSEMBLY_URL = Pattern.compile("(https?://.+)(/assemblies/[a-z0-9]{32})");
    private static final Pattern API_ORIGIN = Pattern.compile("https?://api2(?:[-.]([a-z0-9-]{1,58}))?\\.transloadit\\.com");
    private static final Pattern HOST_URL = Pattern.compile("((https?://[^/?#@\\\\\\s]+)(?:/[^?#\\\\\\s]*[^/?#\\\\\\s])?)/*");
    private static final OkHttpClient ASSEMBLY_HTTP_CLIENT = new OkHttpClient.Builder()
            .addNetworkInterceptor(chain -> {
                Response response = chain.proceed(chain.request());
                String location = response.header("Location");
                if (response.isRedirect() && location != null) {
                    HttpUrl from = chain.request().url();
                    HttpUrl to = from.resolve(location);
                    if (to != null && !(to.scheme().equals(from.scheme()) && to.host().equals(from.host())
                            && to.port() == from.port())) {
                        response.close();
                        throw new IOException("Refused to follow a redirect to another host.");
                    }
                }
                return response;
            }).build();

    /**
     * Creates a client using inline credentials and a custom host.
     *
     * @param key Transloadit API key
     * @param secret Transloadit API secret
     * @param duration signature validity duration in seconds
     * @param hostUrl Transloadit API host
     */
    public AndroidTransloadit(String key, @Nullable String secret, long duration, String hostUrl) {
        super(key, secret, duration, hostUrl);
    }

    /**
     * A new instance to transloadit client
     *
     * @param key User's transloadit key
     * @param secret User's transloadit secret
     * @param hostUrl the host url to the transloadit service
     */
    public AndroidTransloadit(String key, String secret, String hostUrl) {
        this(key, secret, 5 * 60, hostUrl);
    }

    /**
     * A new instance to transloadit client
     *
     * @param key User's transloadit key
     * @param secret User's transloadit secret
     */
    public AndroidTransloadit(String key, String secret) {
        this(key, secret, 5 * 60, DEFAULT_HOST_URL);
    }

    /**
     * A new instance to transloadit client without a secret, using external signature generation.
     *
     * <p>This constructor should be used when you want to generate signatures on your backend
     * server instead of including the secret key in your Android application. This approach
     * significantly improves security by preventing the secret from being extracted from the APK.</p>
     *
     * @param key User's transloadit key
     * @param signatureProvider Provider for generating signatures externally
     * @param duration for how long (in seconds) the request should be valid
     * @param hostUrl the host url to the transloadit service
     */
    public AndroidTransloadit(String key, SignatureProvider signatureProvider, long duration, String hostUrl) {
        super(key, signatureProvider, duration, hostUrl);
    }

    /**
     * A new instance to transloadit client without a secret, using external signature generation.
     *
     * <p>This constructor should be used when you want to generate signatures on your backend
     * server instead of including the secret key in your Android application.</p>
     *
     * @param key User's transloadit key
     * @param signatureProvider Provider for generating signatures externally
     * @param hostUrl the host url to the transloadit service
     */
    public AndroidTransloadit(String key, SignatureProvider signatureProvider, String hostUrl) {
        this(key, signatureProvider, 5 * 60, hostUrl);
    }

    /**
     * A new instance to transloadit client without a secret, using external signature generation.
     *
     * <p>This constructor should be used when you want to generate signatures on your backend
     * server instead of including the secret key in your Android application.</p>
     *
     * @param key User's transloadit key
     * @param signatureProvider Provider for generating signatures externally
     */
    public AndroidTransloadit(String key, SignatureProvider signatureProvider) {
        this(key, signatureProvider, 5 * 60, DEFAULT_HOST_URL);
    }

    /**
     * Creates a new {@link AndroidAssembly} that dispatches callbacks on Android threads.
     *
     * @param listener lifecycle listener that receives callbacks
     * @param context Android context used for configuration
     * @return configured {@link AndroidAssembly}
     */
    public AndroidAssembly newAssembly(AndroidAssemblyListener listener, Context context) {
        return new AndroidAssembly(this, listener, context);
    }

    /**
     * Fetches status directly from an Assembly's {@code assembly_ssl_url}, which needs no signature.
     *
     * @param url Assembly status URL at the Transloadit API or the configured host, or its path on the configured host
     * @return current Assembly status
     * @throws RequestException if the status request fails
     * @throws LocalOperationException if the URL is not an accepted Assembly URL, or waiting to retry fails
     */
    @Override
    public AssemblyResponse getAssemblyByUrl(String url) throws RequestException, LocalOperationException {
        Request request = new Request.Builder().url(resolveAssemblyUrl(url))
                .header("Transloadit-Client", versionInfo).build();
        int retriesLeft = getRetryAttemptsRequestException();
        while (true) {
            try (Response response = ASSEMBLY_HTTP_CLIENT.newCall(request).execute()) {
                return checkStatus(new AssemblyResponse(response));
            } catch (IOException e) {
                boolean qualified = false;
                for (String error : getQualifiedErrorsForRetry()) {
                    if (e.toString().contains(error)) {
                        qualified = true;
                        break;
                    }
                }
                if (retriesLeft-- <= 0 || !qualified) {
                    throw new RequestException(e);
                }
                try {
                    Thread.sleep(getRetryDelay() + new Random().nextInt(1000));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new LocalOperationException(interrupted);
                }
            }
        }
    }

    /**
     * Checks that an answer is the status of an Assembly or an error of the API, and not for example the HTML page of a
     * proxy.
     */
    private static AssemblyResponse checkStatus(AssemblyResponse response) throws RequestException {
        try {
            JSONObject json = response.json();
            if (isText(json.opt("ok")) || isText(json.opt("error"))) {
                return response;
            }
        } catch (Exception e) {
            // Reported below. The JSONException of Android is a checked exception that the Java SDK does not declare.
        }
        throw new RequestException("The API answered with HTTP status " + response.status()
                + ", but without the status of an Assembly.");
    }

    private static boolean isText(Object value) {
        return value instanceof String && !((String) value).isEmpty();
    }

    /**
     * Checks that a value is an Assembly URL at the Transloadit API or the configured host.
     *
     * @param url full URL of the Assembly, or its path on the configured host
     * @return the URL to request, which always uses HTTPS for the Transloadit API
     * @throws LocalOperationException if the value is anything else
     */
    String resolveAssemblyUrl(@Nullable String url) throws LocalOperationException {
        Matcher configuredHost = HOST_URL.matcher(getHostUrl());
        boolean validHost = configuredHost.matches();
        String fullUrl = url == null ? "" : url;
        if (validHost && fullUrl.startsWith("/")) {
            fullUrl = configuredHost.group(1) + fullUrl;
        }
        Matcher assemblyUrl = ASSEMBLY_URL.matcher(fullUrl);
        if (assemblyUrl.matches()) {
            String endpoint = assemblyUrl.group(1);
            String path = assemblyUrl.group(2);
            Matcher apiOrigin = API_ORIGIN.matcher(endpoint);
            if (apiOrigin.matches()) {
                // The API also returns api2.<name>.transloadit.com, but its certificate only covers api2-<name>.
                String name = apiOrigin.group(1) == null ? "" : "-" + apiOrigin.group(1);
                return "https://api2" + name + ".transloadit.com" + path;
            }
            // A proxy with a base path may or may not add it to the URLs in responses.
            if (validHost && (endpoint.equals(configuredHost.group(1)) || endpoint.equals(configuredHost.group(2)))) {
                return endpoint + path;
            }
        }
        throw new LocalOperationException("The provided value is not a valid Assembly URL.");
    }

    /**
     * Internal helper used by tests to inspect the configured API key.
     */
    String getKeyForTesting() {
        return getKeyInternal();
    }

    /**
     * Internal helper used by tests to inspect the configured secret.
     */
    @Nullable
    String getSecretForTesting() {
        return getSecretInternal();
    }

    /**
     * Internal helper used by tests to check whether signing is enabled.
     */
    boolean isSigningEnabledForTesting() {
        return isSigningEnabledInternal();
    }

    /**
     * Determines the current version number of the SDK. This method is called within the constructor
     * of the parent class.
     *
     * @return version number as string
     */
    @Override
    protected String loadVersionInfo() {
        String androidSDKVersion = "";
        String javaSDKVersion = super.loadVersionInfo();
        Properties prop = new Properties();
        String sdkName = "android-sdk";
        String version;

        InputStream in = this.getClass().getResourceAsStream("/android-sdk-version/version.properties");
        try {
            prop.load(in);
            version = String.format("%s:%s",sdkName, prop.getProperty("version").replace("\"", ""));
            in.close();
        } catch (IOException e) {
            throw new RuntimeException(e);
        } catch (NullPointerException npe) {
            version = String.format("%s:%s",sdkName, "0.0.0");
        }

        return String.format("%s, %s", version, javaSDKVersion);
    }

}
