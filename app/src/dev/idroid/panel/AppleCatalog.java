// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.URL;
import java.net.URLEncoder;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLException;

/**
 * User-requested, public iPhone software metadata. No account or purchase API.
 * https://performance-partners.apple.com/search-api
 * https://rss.marketingtools.apple.com/
 */
final class AppleCatalog {
    enum Page {
        SEARCH, FREE, PAID,
        TESTFLIGHT("TestFlight", "899247664"),
        GARAGEBAND("GarageBand", "408709785");

        final String title, id;

        Page() { this(null, null); }

        Page(String title, String id) {
            this.title = title;
            this.id = id;
        }

        boolean software() { return this == SEARCH || id != null; }
    }
    static final int MAX_TERM = 100;
    static final int MAX_BYTES = 768 * 1024;
    private static final int SEARCH_SIZE = 10;
    private static final int CHART_SIZE = 25;
    private static final Pattern REGION = Pattern.compile("[a-zA-Z]{2}");
    private static final Pattern ID = Pattern.compile("[1-9][0-9]{0,11}");
    private static final Pattern VERSION = Pattern.compile("[0-9]+(?:[.][0-9]+)*");
    private static final Pattern CONTROL = Pattern.compile(
            "[\\p{Cc}\\p{Zl}\\p{Zp}\u061c\u200e\u200f\u202a-\u202e\u2066-\u2069]");

    final Page page;
    final String region;
    final String term;

    AppleCatalog(Page page, String region, String term) {
        if (page == null || !validRegion(region) || (page == Page.SEARCH && !validTerm(term)))
            throw new IllegalArgumentException();
        this.page = page;
        this.region = region.toLowerCase(Locale.ROOT);
        this.term = page == Page.SEARCH ? term.trim() : "";
    }

    static String initialRegion(Locale locale) {
        String region = locale.getCountry();
        return validRegion(region) ? region.toUpperCase(Locale.ROOT) : "US";
    }

    static boolean validRegion(String region) {
        if (region == null || !REGION.matcher(region).matches()) return false;
        // Apple's Kosovo storefront uses the user-assigned ISO code XK.
        if ("XK".equalsIgnoreCase(region)) return true;
        for (String country : Locale.getISOCountries())
            if (country.equalsIgnoreCase(region)) return true;
        return false;
    }

    static boolean validTerm(String value) {
        if (value == null || value.length() > MAX_TERM || value.trim().isEmpty()
                || CONTROL.matcher(value).find()) return false;
        // Use the link action for URLs. In particular, do not send a
        // TestFlight invitation to the public search endpoint.
        String lower = value.toLowerCase(Locale.ROOT);
        return !lower.contains("://") && !lower.contains("testflight.apple.com/") && !lower.contains("itms-apps:");
    }

    URL url() throws IOException {
        if (page.id != null) {
            return new URL("https://itunes.apple.com/lookup?entity=software&id=" + page.id
                    + "&country=" + region);
        }
        if (page == Page.SEARCH) {
            return new URL("https://itunes.apple.com/search?term=" + URLEncoder.encode(term, "UTF-8")
                    + "&country=" + region + "&media=software&entity=software&limit=" + SEARCH_SIZE);
        }
        return new URL("https://rss.marketingtools.apple.com/api/v2/" + region + "/apps/"
                + (page == Page.FREE ? "top-free" : "top-paid") + "/" + CHART_SIZE + "/apps.json");
    }

    static final class Item {
        final String name, developer, url;
        final String genre, version, minimumIOS, price;
        final long bytes;

        private Item(String name, String developer, String url, JSONObject software) {
            this.name = name;
            this.developer = developer;
            this.url = url;
            if (software == null) {
                genre = version = minimumIOS = price = null;
                bytes = 0;
                return;
            }
            genre = label(software.opt("primaryGenreName"));
            version = versionNumber(software.opt("version"));
            minimumIOS = versionNumber(software.opt("minimumOsVersion"));
            String size = software.optString("fileSizeBytes", "");
            bytes = ID.matcher(size).matches() ? Long.parseLong(size) : 0;
            // Only public search and lookup responses have a region-specific price.
            // It is display text and is never used to authorize an action.
            String formatted = label(software.opt("formattedPrice"));
            Object amount = software.opt("price");
            double value = amount instanceof Number ? ((Number) amount).doubleValue() : Double.NaN;
            price = formatted != null && formatted.length() <= 24 && !formatted.contains("://")
                    && Double.isFinite(value) && value >= 0
                    ? formatted : null;
        }
    }

    private static String versionNumber(Object field) {
        if (!(field instanceof String)) return null;
        String value = (String) field;
        return value.length() <= 32 && VERSION.matcher(value).matches() ? value : null;
    }

    private static String label(Object field) {
        if (!(field instanceof String)) return null;
        String value = (String) field;
        if (value.length() > 160 || CONTROL.matcher(value).find()) return null;
        String text = value.trim();
        return text.isEmpty() ? null : text;
    }

    // Trust only a software item whose numeric ID and Apple product URL
    // agree. Discard the supplied URL, query and artwork.
    private Item item(JSONObject object) {
        boolean search = page.software();
        if (object == null || !(search ? "software" : "apps").equals(object.opt("kind"))) return null;
        Object value = object.opt(search ? "trackId" : "id");
        if (search ? !(value instanceof Long || value instanceof Integer) : !(value instanceof String)) return null;
        String id = value.toString();
        if (!ID.matcher(id).matches() || (page.id != null && !page.id.equals(id))) return null;
        String url = "https://apps.apple.com/app/id" + id;
        Object link = object.opt(search ? "trackViewUrl" : "url");
        if (!(link instanceof String) || !url.equals(AppleLink.fromView((String) link))) return null;
        String name = label(object.opt(search ? "trackName" : "name"));
        String developer = label(object.opt("artistName"));
        if (name == null || developer == null) return null;
        String root = "https://apps.apple.com/" + region + "/app/";
        return new Item(name, developer, root + "id" + id,
                search && ((String) link).startsWith(root) ? object : null);
    }

    List<Item> parse(String body) throws IOException {
        try {
            JSONObject root = new JSONObject(body);
            boolean search = page.software();
            JSONObject data = search ? root : root.getJSONObject("feed");
            if (!search && !region.equalsIgnoreCase(data.getString("country"))) throw new IOException();
            JSONArray rows = data.getJSONArray("results");
            int limit = page.id != null ? 1 : search ? SEARCH_SIZE : CHART_SIZE;
            if (rows.length() > limit
                    || search && !Integer.valueOf(rows.length()).equals(data.opt("resultCount")))
                throw new IOException();
            List<Item> items = new ArrayList<>();
            Set<String> unique = new HashSet<>();
            for (int i = 0; i < rows.length(); i++) {
                Item item = item(rows.optJSONObject(i));
                if (item != null && unique.add(item.url)) items.add(item);
            }
            if (items.isEmpty() && (!search || rows.length() != 0)) throw new IOException();
            return items;
        } catch (JSONException invalid) {
            throw new IOException();
        }
    }

    static final class TooFrequent extends IOException {}

    // Never display an exception message. It can contain a search query,
    // a resolved address or information about an intermediate network.
    enum Issue { LIMIT, DNS, TIMEOUT, TLS, CONNECTION, SERVER, RESPONSE, OTHER }

    private static final class ResponseFailure extends IOException {
        final Issue issue;
        ResponseFailure(Issue issue) { this.issue = issue; }
    }

    static Issue issue(Exception failure) {
        if (failure instanceof TooFrequent) return Issue.LIMIT;
        if (failure instanceof ResponseFailure) return ((ResponseFailure) failure).issue;
        if (failure instanceof UnknownHostException) return Issue.DNS;
        if (failure instanceof SocketTimeoutException) return Issue.TIMEOUT;
        if (failure instanceof SSLException) return Issue.TLS;
        if (failure instanceof java.net.SocketException) return Issue.CONNECTION;
        return Issue.OTHER;
    }

    static void checkResponse(int status, long bytes) throws IOException {
        if (status == 429) throw new TooFrequent();
        if (status == 408 || status == 504) throw new SocketTimeoutException();
        if (status >= 500 && status < 600) throw new ResponseFailure(Issue.SERVER);
        if (status != 200 || bytes > MAX_BYTES) throw new ResponseFailure(Issue.RESPONSE);
    }

    // Apple documents approximately 20 Search API calls per minute.
    // Reserve a slot even for a lookup that never reached the server.
    private static long lastSearch;
    static synchronized void reserveSearch(long now) throws TooFrequent {
        if (lastSearch != 0 && now - lastSearch < 3_000_000_000L) throw new TooFrequent();
        lastSearch = now;
    }

    static String read(InputStream stream, long start) throws IOException {
        byte[] buffer = new byte[8192];
        ByteArrayOutputStream data = new ByteArrayOutputStream(16384);
        for (int n; (n = stream.read(buffer)) != -1;) {
            if (Thread.currentThread().isInterrupted()) throw new IOException();
            if (System.nanoTime() - start > 15_000_000_000L) throw new SocketTimeoutException();
            if (n > MAX_BYTES - data.size()) throw new ResponseFailure(Issue.RESPONSE);
            data.write(buffer, 0, n);
        }
        return data.toString("UTF-8");
    }

    interface Attempt {
        List<Item> load(long start) throws IOException;
    }

    List<Item> fetch() throws IOException {
        return withDnsRecovery(this::request);
    }

    List<Item> withDnsRecovery(Attempt attempt) throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new IOException();
        long start = System.nanoTime();
        if (page.software()) reserveSearch(start);
        try {
            return attempt.load(start);
        } catch (UnknownHostException failure) {
            // A new default network can briefly reject the first lookup
            // before HTTPS even starts. Let Android's short negative DNS
            // cache expire once. Never switch resolvers or retry a response,
            // slow DNS, a TLS failure or a cancelled page.
            if (System.nanoTime() - start > 1_000_000_000L) throw failure;
            try {
                Thread.sleep(3200);
            } catch (InterruptedException cancelled) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException();
            }
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
            long now = System.nanoTime();
            if (now - start > 6_000_000_000L) throw failure;
            if (page.software()) reserveSearch(now);
            return attempt.load(start);
        }
    }

    private List<Item> request(long start) throws IOException {
        HttpsURLConnection connection = (HttpsURLConnection) url().openConnection();
        try {
            connection.setConnectTimeout(6000);
            connection.setReadTimeout(6000);
            connection.setUseCaches(false);
            connection.setAllowUserInteraction(false);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("User-Agent", "S23Lab");
            int status = connection.getResponseCode();
            if (Thread.currentThread().isInterrupted()) throw new IOException();
            checkResponse(status, connection.getContentLengthLong());
            try (InputStream stream = connection.getInputStream()) {
                String body = read(stream, start);
                if (Thread.currentThread().isInterrupted()) throw new IOException();
                try {
                    return parse(body);
                } catch (IOException invalid) {
                    throw new ResponseFailure(Issue.RESPONSE);
                }
            } catch (UnknownHostException afterHeaders) {
                throw new ResponseFailure(Issue.DNS);
            }
        } finally {
            connection.disconnect();
        }
    }
}
