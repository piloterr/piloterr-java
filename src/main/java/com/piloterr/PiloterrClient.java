package com.piloterr;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import java.util.function.Function;
import com.piloterr.params.*;

/**
 * Official Piloterr API client. Create one instance and reuse it; it is thread-safe.
 *
 * <pre>{@code
 * PiloterrClient client = PiloterrClient.fromEnv(); // reads PILOTERR_API_KEY
 * ApiResponse response = client.amazonProduct(AmazonProductParams.builder().query("B09DFCB66S").build());
 * }</pre>
 */
public final class PiloterrClient {
  /** Production API origin. */
  public static final String DEFAULT_BASE_URL = "https://api.piloterr.com";

  /** Default client-side deadline per request. */
  public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(120);

  /** Environment variable read by {@link #fromEnv()}. */
  public static final String API_KEY_ENVIRONMENT_VARIABLE = "PILOTERR_API_KEY";

  /** SDK version sent in the User-Agent header. */
  public static final String VERSION = "0.2.0";

  /** Job statuses {@link #waitForJob} stops on. */
  public static final List<String> JOB_TERMINAL_STATUSES = List.of("CompletedJob", "Error", "NotFound", "BadRequest");

  /** Tasks run at the same time by {@link #batch}. */
  public static final int DEFAULT_CONCURRENCY = 10;

  /** Retries after a network error or a 408, 429, 500, 502, 503 or 504 response. */
  public static final int MAX_RETRIES = 3;

  /** Each retry waits this many times longer than the previous one (a Retry-After header wins). */
  public static final double RETRY_BACKOFF_FACTOR = 1.5;

  /** Delay before the first retry. */
  public static final Duration DEFAULT_RETRY_DELAY = Duration.ofSeconds(1);

  /** Longest delay between two attempts. */
  public static final Duration MAX_RETRY_DELAY = Duration.ofSeconds(30);

  private static final Set<Integer> RETRYABLE_STATUSES = Set.of(408, 500, 502, 503, 504);

  private static final List<String> ERROR_MESSAGE_KEYS = List.of("error", "message", "error_message", "detail");

  private final String apiKey;
  private final String baseUrl;
  private final Duration timeout;
  private final Map<String, String> headers;
  private final PiloterrTransport transport;
  private final int maxRetries;
  private final Duration retryDelay;

  private PiloterrClient(Builder builder) {
    String key = builder.apiKey;
    if (key == null || key.isBlank()) {
      throw new PiloterrConfigurationException(
          "A non-blank Piloterr API key is required. Pass apiKey(...) or set " + API_KEY_ENVIRONMENT_VARIABLE + ".");
    }
    if (key.indexOf('\r') >= 0 || key.indexOf('\n') >= 0) {
      throw new PiloterrConfigurationException("The Piloterr API key cannot be used in an HTTP header.");
    }
    String base = builder.baseUrl.replaceAll("/+$", "");
    URI uri;
    try {
      uri = URI.create(base);
    } catch (IllegalArgumentException e) {
      throw new PiloterrConfigurationException("baseUrl must be an absolute http or https URL.", e);
    }
    if (!("https".equals(uri.getScheme()) || "http".equals(uri.getScheme())) || uri.getHost() == null) {
      throw new PiloterrConfigurationException("baseUrl must be an absolute http or https URL.");
    }
    if (builder.timeout != null && (builder.timeout.isNegative() || builder.timeout.isZero())) {
      throw new PiloterrConfigurationException("timeout must be positive, or null to disable it.");
    }
    this.apiKey = key;
    this.baseUrl = base;
    this.timeout = builder.timeout;
    this.headers = Map.copyOf(builder.headers);
    if (builder.maxRetries < 0) {
      throw new PiloterrConfigurationException("maxRetries must be zero or more.");
    }
    if (builder.retryDelay == null || builder.retryDelay.isNegative()) {
      throw new PiloterrConfigurationException("retryDelay must be zero or more.");
    }
    this.maxRetries = builder.maxRetries;
    this.retryDelay = builder.retryDelay;
    this.transport = builder.transport != null ? builder.transport : PiloterrTransport.defaultTransport();
  }

  /** Creates a client that reads the API key from {@value #API_KEY_ENVIRONMENT_VARIABLE}. */
  public static PiloterrClient fromEnv() {
    return builder().build();
  }

  /** Creates a client with an explicit API key. */
  public static PiloterrClient of(String apiKey) {
    return builder().apiKey(apiKey).build();
  }

  /** Returns a new builder. The API key defaults to {@value #API_KEY_ENVIRONMENT_VARIABLE}. */
  public static Builder builder() {
    return new Builder();
  }

  /**
   * Sends any request, including endpoints released after this SDK version. GET parameters travel
   * in the query string; POST parameters travel in a JSON body.
   */
  public ApiResponse request(String method, String path, Map<String, ?> params) {
    return request(method, path, params, RequestOptions.defaults());
  }

  /** {@link #request(String, String, Map)} with per-request options. */
  public ApiResponse request(String method, String path, Map<String, ?> params, RequestOptions options) {
    String verb = method == null ? "" : method.toUpperCase(Locale.ROOT);
    return send(verb, path, params == null ? Map.of() : params, options, false);
  }

  /**
   * Polls {@code GET /v1/jobs/{id}} until the job reaches a terminal status. The delay starts at {@code
   * interval} (default 3 s) and grows 1.5x per poll up to 60 s; {@code timeout} defaults to 12 hours.
   *
   * @param onProgress called with the job document after every poll, may be null
   */
  public ApiResponse waitForJob(String jobId, Duration interval, Duration timeout, Consumer<JsonNode> onProgress) {
    if (jobId == null || jobId.isBlank()) {
      throw new PiloterrSerializationException("A non-blank job id is required.", "id");
    }
    Duration pause = interval == null ? Duration.ofSeconds(3) : interval;
    Duration deadline = timeout == null ? Duration.ofHours(12) : timeout;
    Duration maxPause = pause.compareTo(Duration.ofMinutes(1)) > 0 ? pause : Duration.ofMinutes(1);
    long started = System.nanoTime();
    while (true) {
      ApiResponse last = request("GET", "/v1/jobs/{id}", Map.of("id", jobId));
      JsonNode job = last.json();
      if (onProgress != null) {
        onProgress.accept(job);
      }
      if (JOB_TERMINAL_STATUSES.contains(job.path("status").asText(""))) {
        return last;
      }
      if (Duration.ofNanos(System.nanoTime() - started).plus(pause).compareTo(deadline) > 0) {
        throw new PiloterrJobTimeoutException(jobId, last);
      }
      try {
        Thread.sleep(pause.toMillis());
        Duration next = Duration.ofMillis(pause.toMillis() * 3 / 2);
        pause = next.compareTo(maxPause) > 0 ? maxPause : next;
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new PiloterrTransportException("waitForJob was interrupted.", e);
      }
    }
  }

  /** Polls a job with the default interval (3 s, growing to 60 s) and timeout (12 h). */
  public ApiResponse waitForJob(String jobId) {
    return waitForJob(jobId, null, null, null);
  }

  /**
   * ABC News Australia Article. Read one ABC News Australia story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/abcnetau/article}
   */
  public ApiResponse abcnetauArticle(AbcnetauArticleParams params) {
    return abcnetauArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/abcnetau/article} with per-request options. */
  public ApiResponse abcnetauArticle(AbcnetauArticleParams params, RequestOptions options) {
    return call("abcnetau_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * ABC News Australia Search. List ABC News Australia stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/abcnetau/search}
   */
  public ApiResponse abcnetauSearch(AbcnetauSearchParams params) {
    return abcnetauSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/abcnetau/search} with per-request options. */
  public ApiResponse abcnetauSearch(AbcnetauSearchParams params, RequestOptions options) {
    return call("abcnetau_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * About You Product. Read one About You product from a product URL or a keyword. A keyword opens the first search hit. Set region when the query does not already name the shop. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/aboutyou/product}
   */
  public ApiResponse aboutyouProduct(AboutyouProductParams params) {
    return aboutyouProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/aboutyou/product} with per-request options. */
  public ApiResponse aboutyouProduct(AboutyouProductParams params, RequestOptions options) {
    return call("aboutyou_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * About You Search. Search an About You shop with a keyword or a search URL. Pick the country with region, or let a full link choose the shop. Cards include brand, price, and the product link. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/aboutyou/search}
   */
  public ApiResponse aboutyouSearch(AboutyouSearchParams params) {
    return aboutyouSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/aboutyou/search} with per-request options. */
  public ApiResponse aboutyouSearch(AboutyouSearchParams params, RequestOptions options) {
    return call("aboutyou_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Action Product. Action Product API: fetch full product page data from a product ID or URL on Action.com. Returns pricing, specs, images, breadcrumbs and availability via browser rendering. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/action/product}
   */
  public ApiResponse actionProduct(ActionProductParams params) {
    return actionProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/action/product} with per-request options. */
  public ApiResponse actionProduct(ActionProductParams params, RequestOptions options) {
    return call("action_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Action Search. Action Search API: search product listings by keyword or URL on Action.com across European locales. Returns prices, images, locale, currency and pagination via browser rendering. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/action/search}
   */
  public ApiResponse actionSearch(ActionSearchParams params) {
    return actionSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/action/search} with per-request options. */
  public ApiResponse actionSearch(ActionSearchParams params, RequestOptions options) {
    return call("action_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Actu-Environnement Article. Read one Actu-Environnement story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/actuenvironnement/article}
   */
  public ApiResponse actuenvironnementArticle(ActuenvironnementArticleParams params) {
    return actuenvironnementArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/actuenvironnement/article} with per-request options. */
  public ApiResponse actuenvironnementArticle(ActuenvironnementArticleParams params, RequestOptions options) {
    return call("actuenvironnement_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Actu-Environnement Search. List Actu-Environnement stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/actuenvironnement/search}
   */
  public ApiResponse actuenvironnementSearch(ActuenvironnementSearchParams params) {
    return actuenvironnementSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/actuenvironnement/search} with per-request options. */
  public ApiResponse actuenvironnementSearch(ActuenvironnementSearchParams params, RequestOptions options) {
    return call("actuenvironnement_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Adidas Product. Read an adidas.fr product, including the selling price and the sizes shown on the page. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/adidas/product}
   */
  public ApiResponse adidasProduct(AdidasProductParams params) {
    return adidasProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/adidas/product} with per-request options. */
  public ApiResponse adidasProduct(AdidasProductParams params, RequestOptions options) {
    return call("adidas_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Adidas Search. Search adidas.fr by keyword and return product cards with the current selling price. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/adidas/search}
   */
  public ApiResponse adidasSearch(AdidasSearchParams params) {
    return adidasSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/adidas/search} with per-request options. */
  public ApiResponse adidasSearch(AdidasSearchParams params, RequestOptions options) {
    return call("adidas_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Aeromotors Product. One car part from aeromotors.fi. query is the full product URL. Prices stay in euros. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/aeromotors/product}
   */
  public ApiResponse aeromotorsProduct(AeromotorsProductParams params) {
    return aeromotorsProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/aeromotors/product} with per-request options. */
  public ApiResponse aeromotorsProduct(AeromotorsProductParams params, RequestOptions options) {
    return call("aeromotors_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Aeromotors Search. Car parts and accessories on aeromotors.fi. query is a parts keyword such as bosch, or a full search URL. page starts at 1. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/aeromotors/search}
   */
  public ApiResponse aeromotorsSearch(AeromotorsSearchParams params) {
    return aeromotorsSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/aeromotors/search} with per-request options. */
  public ApiResponse aeromotorsSearch(AeromotorsSearchParams params, RequestOptions options) {
    return call("aeromotors_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * AIDA Cruise Search. Search AIDA cruises on aida.de. Returns dated departures with ship, ports, price in EUR, and pagination. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/aida/search}
   */
  public ApiResponse aidaSearch(AidaSearchParams params) {
    return aidaSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/aida/search} with per-request options. */
  public ApiResponse aidaSearch(AidaSearchParams params, RequestOptions options) {
    return call("aida_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Aldi Product. Aldi Product API: fetch full product page data from an Aldi URL or path slug. Returns pricing, images, description, category and cooling flags. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/aldi/product}
   */
  public ApiResponse aldiProduct(AldiProductParams params) {
    return aldiProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/aldi/product} with per-request options. */
  public ApiResponse aldiProduct(AldiProductParams params, RequestOptions options) {
    return call("aldi_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Aldi Search. Aldi Search API: list products from an Aldi category page URL or path across FR, DE, NL and Canarias shops. Returns prices, thumbnails and pagination. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/aldi/search}
   */
  public ApiResponse aldiSearch(AldiSearchParams params) {
    return aldiSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/aldi/search} with per-request options. */
  public ApiResponse aldiSearch(AldiSearchParams params, RequestOptions options) {
    return call("aldi_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Alibaba Product. Alibaba Product API. Fetch a full B2B product page by URL or product ID with optional locale subdomain. Browser rendering returns tiered pricing, seller profile and lead times. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/alibaba/product}
   */
  public ApiResponse alibabaProduct(AlibabaProductParams params) {
    return alibabaProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/alibaba/product} with per-request options. */
  public ApiResponse alibabaProduct(AlibabaProductParams params, RequestOptions options) {
    return call("alibaba_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Alibaba Search. Alibaba Search API. Query B2B product listings by keyword or search URL across 17 locale subdomains. Request mode returns prices, MOQ, seller data and pagination. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/alibaba/search}
   */
  public ApiResponse alibabaSearch(AlibabaSearchParams params) {
    return alibabaSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/alibaba/search} with per-request options. */
  public ApiResponse alibabaSearch(AlibabaSearchParams params, RequestOptions options) {
    return call("alibaba_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * AliExpress Product. AliExpress Product API: scrape live /item/ product pages from a full URL. Get title, images, seller identity, pricing, specs, delivery, and FAQs as JSON via browser rendering. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/aliexpress/product}
   */
  public ApiResponse aliexpressProduct(AliexpressProductParams params) {
    return aliexpressProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/aliexpress/product} with per-request options. */
  public ApiResponse aliexpressProduct(AliexpressProductParams params, RequestOptions options) {
    return call("aliexpress_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * AliExpress Reviews. AliExpress Reviews API: list buyer reviews for a product id or item URL. Each review includes author, star rating, text, date, and photos when the buyer attached them. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/aliexpress/product/reviews}
   */
  public ApiResponse aliexpressProductReviews(AliexpressProductReviewsParams params) {
    return aliexpressProductReviews(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/aliexpress/product/reviews} with per-request options. */
  public ApiResponse aliexpressProductReviews(AliexpressProductReviewsParams params, RequestOptions options) {
    return call("aliexpress_product_reviews", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * AliExpress Search. AliExpress Search API: search by keyword or wholesale URL and get product listings with prices, ratings, sold counts, and pagination as JSON via browser rendering. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/aliexpress/search}
   */
  public ApiResponse aliexpressSearch(AliexpressSearchParams params) {
    return aliexpressSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/aliexpress/search} with per-request options. */
  public ApiResponse aliexpressSearch(AliexpressSearchParams params, RequestOptions options) {
    return call("aliexpress_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * AliExpress Store Product. AliExpress Store Product API: list products from an AliExpress seller store by URL or store ID. Returns store metadata and product cards (~40 SSR items) as JSON via browser rendering. Pagination is not supported. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/aliexpress/store/product}
   */
  public ApiResponse aliexpressStoreProduct(AliexpressStoreProductParams params) {
    return aliexpressStoreProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/aliexpress/store/product} with per-request options. */
  public ApiResponse aliexpressStoreProduct(AliexpressStoreProductParams params, RequestOptions options) {
    return call("aliexpress_store_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Al Jazeera Article. Read one Al Jazeera story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/aljazeera/article}
   */
  public ApiResponse aljazeeraArticle(AljazeeraArticleParams params) {
    return aljazeeraArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/aljazeera/article} with per-request options. */
  public ApiResponse aljazeeraArticle(AljazeeraArticleParams params, RequestOptions options) {
    return call("aljazeera_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Al Jazeera Search. List Al Jazeera stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/aljazeera/search}
   */
  public ApiResponse aljazeeraSearch(AljazeeraSearchParams params) {
    return aljazeeraSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/aljazeera/search} with per-request options. */
  public ApiResponse aljazeeraSearch(AljazeeraSearchParams params, RequestOptions options) {
    return call("aljazeera_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Allegro Product. Allegro Product API. Extract full product page data from allegro.pl by URL (/produkt/, /oferta/, /ogloszenie/). Browser rendering, 300 credits per call. Pair with Allegro Search (300 credits) for listing discovery. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/allegro/product}
   */
  public ApiResponse allegroProduct(AllegroProductParams params) {
    return allegroProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/allegro/product} with per-request options. */
  public ApiResponse allegroProduct(AllegroProductParams params, RequestOptions options) {
    return call("allegro_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Allegro Search. Allegro Search API. Query product listings by keyword, optional page number, or full allegro.pl listing URL. Returns results with prices, sellers, sponsorship flags and pagination. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/allegro/search}
   */
  public ApiResponse allegroSearch(AllegroSearchParams params) {
    return allegroSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/allegro/search} with per-request options. */
  public ApiResponse allegroSearch(AllegroSearchParams params, RequestOptions options) {
    return call("allegro_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Al-Monitor Article. Read one Al-Monitor story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/almonitor/article}
   */
  public ApiResponse almonitorArticle(AlmonitorArticleParams params) {
    return almonitorArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/almonitor/article} with per-request options. */
  public ApiResponse almonitorArticle(AlmonitorArticleParams params, RequestOptions options) {
    return call("almonitor_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Al-Monitor Search. List Al-Monitor stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/almonitor/search}
   */
  public ApiResponse almonitorSearch(AlmonitorSearchParams params) {
    return almonitorSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/almonitor/search} with per-request options. */
  public ApiResponse almonitorSearch(AlmonitorSearchParams params, RequestOptions options) {
    return call("almonitor_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Amazon Product. Efficiently extract product details from Amazon for dynamic retail insights, including price, stock, features, and seller data. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/amazon/product}
   */
  public ApiResponse amazonProduct(AmazonProductParams params) {
    return amazonProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/amazon/product} with per-request options. */
  public ApiResponse amazonProduct(AmazonProductParams params, RequestOptions options) {
    return call("amazon_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Amazon Product Offer. Efficiently extract details of third-party seller offers for any Amazon product across multiple marketplaces. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/amazon/product/offer}
   */
  public ApiResponse amazonProductOffer(AmazonProductOfferParams params) {
    return amazonProductOffer(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/amazon/product/offer} with per-request options. */
  public ApiResponse amazonProductOffer(AmazonProductOfferParams params, RequestOptions options) {
    return call("amazon_product_offer", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Amazon Search. Efficiently scrape Amazon search results for real-time product data and insights across multiple Amazon marketplaces. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/amazon/search}
   */
  public ApiResponse amazonSearch(AmazonSearchParams params) {
    return amazonSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/amazon/search} with per-request options. */
  public ApiResponse amazonSearch(AmazonSearchParams params, RequestOptions options) {
    return call("amazon_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Apartments Property. Extract a full Apartments.com rental listing from a property URL, including amenities, gallery, description, geolocation, and unit details via browser rendering. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/apartments/property}
   */
  public ApiResponse apartmentsProperty(ApartmentsPropertyParams params) {
    return apartmentsProperty(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/apartments/property} with per-request options. */
  public ApiResponse apartmentsProperty(ApartmentsPropertyParams params, RequestOptions options) {
    return call("apartments_property", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Apartments Search. Search Apartments.com rentals from a full city or browse URL and retrieve prices, photos, addresses, phone numbers, and pagination via browser rendering. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/apartments/search}
   */
  public ApiResponse apartmentsSearch(ApartmentsSearchParams params) {
    return apartmentsSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/apartments/search} with per-request options. */
  public ApiResponse apartmentsSearch(ApartmentsSearchParams params, RequestOptions options) {
    return call("apartments_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Apotea Product. One product on apotea.se. query is the full product URL. Prices stay in SEK. Alvedon 500 mg 20 tablets is 34 kr, brand Alvedon, sku 5212, availability Fler än 100 st i lager. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/apotea/product}
   */
  public ApiResponse apoteaProduct(ApoteaProductParams params) {
    return apoteaProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/apotea/product} with per-request options. */
  public ApiResponse apoteaProduct(ApoteaProductParams params, RequestOptions options) {
    return call("apotea_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Apotea Search. Search apotea.se. query is a keyword such as alvedon, or a full search URL. Prices stay in SEK. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/apotea/search}
   */
  public ApiResponse apoteaSearch(ApoteaSearchParams params) {
    return apoteaSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/apotea/search} with per-request options. */
  public ApiResponse apoteaSearch(ApoteaSearchParams params, RequestOptions options) {
    return call("apotea_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Argenprop Property. Read one Argenprop listing from its URL or id. You get price, address, rooms, expenses, and the agent when the page shows them. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/argenprop/property}
   */
  public ApiResponse argenpropProperty(ArgenpropPropertyParams params) {
    return argenpropProperty(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/argenprop/property} with per-request options. */
  public ApiResponse argenpropProperty(ArgenpropPropertyParams params, RequestOptions options) {
    return call("argenprop_property", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Argenprop Search. Search Argenprop by neighbourhood or city. Set operation to venta or alquiler, and property_type such as departamentos or casas. Page with pagina. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/argenprop/search}
   */
  public ApiResponse argenpropSearch(ArgenpropSearchParams params) {
    return argenpropSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/argenprop/search} with per-request options. */
  public ApiResponse argenpropSearch(ArgenpropSearchParams params, RequestOptions options) {
    return call("argenprop_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Argos Product. Read one Argos UK product. Pass the numeric product id in query, or the product URL. You get the price in pounds, brand, rating, and images. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/argos/product}
   */
  public ApiResponse argosProduct(ArgosProductParams params) {
    return argosProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/argos/product} with per-request options. */
  public ApiResponse argosProduct(ArgosProductParams params, RequestOptions options) {
    return call("argos_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Argos Search. Search the Argos UK catalogue by keyword and page the results. Prices are in pounds. A one-word query that Argos turns into a brand page with no product cards returns no results. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/argos/search}
   */
  public ApiResponse argosSearch(ArgosSearchParams params) {
    return argosSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/argos/search} with per-request options. */
  public ApiResponse argosSearch(ArgosSearchParams params, RequestOptions options) {
    return call("argos_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Ars Technica Article. Read one Ars Technica story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/arstechnica/article}
   */
  public ApiResponse arstechnicaArticle(ArstechnicaArticleParams params) {
    return arstechnicaArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/arstechnica/article} with per-request options. */
  public ApiResponse arstechnicaArticle(ArstechnicaArticleParams params, RequestOptions options) {
    return call("arstechnica_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Ars Technica Search. List Ars Technica stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/arstechnica/search}
   */
  public ApiResponse arstechnicaSearch(ArstechnicaSearchParams params) {
    return arstechnicaSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/arstechnica/search} with per-request options. */
  public ApiResponse arstechnicaSearch(ArstechnicaSearchParams params, RequestOptions options) {
    return call("arstechnica_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * arXiv Paper. Fetch one arXiv paper by id or by an abs, pdf, or html URL. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/arxiv/paper}
   */
  public ApiResponse arxivPaper(ArxivPaperParams params) {
    return arxivPaper(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/arxiv/paper} with per-request options. */
  public ApiResponse arxivPaper(ArxivPaperParams params, RequestOptions options) {
    return call("arxiv_paper", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * arXiv Search. Search arXiv papers by keyword, author query such as au:einstein, or arXiv id. A paper URL returns 400. Page through results when the match count is large. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/arxiv/search}
   */
  public ApiResponse arxivSearch(ArxivSearchParams params) {
    return arxivSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/arxiv/search} with per-request options. */
  public ApiResponse arxivSearch(ArxivSearchParams params, RequestOptions options) {
    return call("arxiv_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * The Asahi Shimbun Article. Read one The Asahi Shimbun story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/asahi/article}
   */
  public ApiResponse asahiArticle(AsahiArticleParams params) {
    return asahiArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/asahi/article} with per-request options. */
  public ApiResponse asahiArticle(AsahiArticleParams params, RequestOptions options) {
    return call("asahi_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * The Asahi Shimbun Search. List The Asahi Shimbun stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/asahi/search}
   */
  public ApiResponse asahiSearch(AsahiSearchParams params) {
    return asahiSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/asahi/search} with per-request options. */
  public ApiResponse asahiSearch(AsahiSearchParams params, RequestOptions options) {
    return call("asahi_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * ASOS Product. Read an ASOS product, including the selling price and sizes in stock. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/asos/product}
   */
  public ApiResponse asosProduct(AsosProductParams params) {
    return asosProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/asos/product} with per-request options. */
  public ApiResponse asosProduct(AsosProductParams params, RequestOptions options) {
    return call("asos_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * ASOS Search. Search ASOS by keyword and return product cards with the current selling price. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/asos/search}
   */
  public ApiResponse asosSearch(AsosSearchParams params) {
    return asosSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/asos/search} with per-request options. */
  public ApiResponse asosSearch(AsosSearchParams params, RequestOptions options) {
    return call("asos_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Auchan Product. Effortlessly extract product details from Auchan for dynamic business insights, including nutritional information, ingredients, ratings, and reviews. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/auchan/product}
   */
  public ApiResponse auchanProduct(AuchanProductParams params) {
    return auchanProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/auchan/product} with per-request options. */
  public ApiResponse auchanProduct(AuchanProductParams params, RequestOptions options) {
    return call("auchan_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Auchan Search. Extract Auchan product listings from keyword searches for insightful market analysis and competitive edge. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/auchan/search}
   */
  public ApiResponse auchanSearch(AuchanSearchParams params) {
    return auchanSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/auchan/search} with per-request options. */
  public ApiResponse auchanSearch(AuchanSearchParams params, RequestOptions options) {
    return call("auchan_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Autoblog Article. Read one Autoblog story: headline, byline, timestamps, and paragraphs. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/autoblog/article}
   */
  public ApiResponse autoblogArticle(AutoblogArticleParams params) {
    return autoblogArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/autoblog/article} with per-request options. */
  public ApiResponse autoblogArticle(AutoblogArticleParams params, RequestOptions options) {
    return call("autoblog_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Autoblog Search. List Autoblog stories from the front page or a keyword. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/autoblog/search}
   */
  public ApiResponse autoblogSearch(AutoblogSearchParams params) {
    return autoblogSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/autoblog/search} with per-request options. */
  public ApiResponse autoblogSearch(AutoblogSearchParams params, RequestOptions options) {
    return call("autoblog_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Autodoc Product. Scrape Autodoc product pages: price, specs, EAN, images, compatibility, and TecDoc-related vehicle data via the Related endpoint. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/autodoc/product}
   */
  public ApiResponse autodocProduct(AutodocProductParams params) {
    return autodocProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/autodoc/product} with per-request options. */
  public ApiResponse autodocProduct(AutodocProductParams params, RequestOptions options) {
    return call("autodoc_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Autodoc Product Related. Vehicle fitment lines per maker for an Autodoc product. All parameters from Product fetch.params are required. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/autodoc/product/related}
   */
  public ApiResponse autodocProductRelated(AutodocProductRelatedParams params) {
    return autodocProductRelated(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/autodoc/product/related} with per-request options. */
  public ApiResponse autodocProductRelated(AutodocProductRelatedParams params, RequestOptions options) {
    return call("autodoc_product_related", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Autodoc Search. Search Autodoc by URL: keyword pages use /search?keyword=… (e.g. frein on auto-doc.fr). Extract product cards, prices, and pagination. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/autodoc/search}
   */
  public ApiResponse autodocSearch(AutodocSearchParams params) {
    return autodocSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/autodoc/search} with per-request options. */
  public ApiResponse autodocSearch(AutodocSearchParams params, RequestOptions options) {
    return call("autodoc_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Auto Europe Result. Read one vehicle from an Auto Europe quote. Pass the offer id from Search, with the same pickup and dates. You get the supplier, the SIPP code, and the package prices. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/autoeurope/result}
   */
  public ApiResponse autoeuropeResult(AutoeuropeResultParams params) {
    return autoeuropeResult(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/autoeurope/result} with per-request options. */
  public ApiResponse autoeuropeResult(AutoeuropeResultParams params, RequestOptions options) {
    return call("autoeurope_result", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Auto Europe Search. Quote a rental car on Auto Europe. Pass pickup, pickup date, and dropoff date. Region chooses the country site and its currency. The whole quote comes back on one page. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/autoeurope/search}
   */
  public ApiResponse autoeuropeSearch(AutoeuropeSearchParams params) {
    return autoeuropeSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/autoeurope/search} with per-request options. */
  public ApiResponse autoeuropeSearch(AutoeuropeSearchParams params, RequestOptions options) {
    return call("autoeurope_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * AutoScout24 Ad. Read one AutoScout24 listing, including an inactive ad that still exposes the listing. Price, vehicle, seller, and location. (100 credits) Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/autoscout24/ad}
   */
  public ApiResponse autoscout24Ad(Autoscout24AdParams params) {
    return autoscout24Ad(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/autoscout24/ad} with per-request options. */
  public ApiResponse autoscout24Ad(Autoscout24AdParams params, RequestOptions options) {
    return call("autoscout24_ad", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * AutoScout24 Search. Search AutoScout24 listings from a search URL. Each card has make, model, numeric price, mileage, and the listing URL. (100 credits) Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/autoscout24/search}
   */
  public ApiResponse autoscout24Search(Autoscout24SearchParams params) {
    return autoscout24Search(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/autoscout24/search} with per-request options. */
  public ApiResponse autoscout24Search(Autoscout24SearchParams params, RequestOptions options) {
    return call("autoscout24_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Autotrader Ad. Extract full vehicle details from an AutoTrader UK car-details URL, including price, specs, gallery, seller, and description via browser rendering. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/autotrader/ad}
   */
  public ApiResponse autotraderAd(AutotraderAdParams params) {
    return autotraderAd(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/autotrader/ad} with per-request options. */
  public ApiResponse autotraderAd(AutotraderAdParams params, RequestOptions options) {
    return call("autotrader_ad", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Autotrader Search. Search AutoTrader UK listings from a car-search URL and retrieve prices, specs, photos, seller info, and pagination via browser rendering. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/autotrader/search}
   */
  public ApiResponse autotraderSearch(AutotraderSearchParams params) {
    return autotraderSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/autotrader/search} with per-request options. */
  public ApiResponse autotraderSearch(AutotraderSearchParams params, RequestOptions options) {
    return call("autotrader_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * BBC Article. Read one BBC story: headline, byline, timestamps, topics, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/bbc/article}
   */
  public ApiResponse bbcArticle(BbcArticleParams params) {
    return bbcArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/bbc/article} with per-request options. */
  public ApiResponse bbcArticle(BbcArticleParams params, RequestOptions options) {
    return call("bbc_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * BBC Search. List BBC News stories from the front page, a section URL, or a keyword search. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/bbc/search}
   */
  public ApiResponse bbcSearch(BbcSearchParams params) {
    return bbcSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/bbc/search} with per-request options. */
  public ApiResponse bbcSearch(BbcSearchParams params, RequestOptions options) {
    return call("bbc_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Bellingcat Article. Read one Bellingcat story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/bellingcat/article}
   */
  public ApiResponse bellingcatArticle(BellingcatArticleParams params) {
    return bellingcatArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/bellingcat/article} with per-request options. */
  public ApiResponse bellingcatArticle(BellingcatArticleParams params, RequestOptions options) {
    return call("bellingcat_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Bellingcat Search. List Bellingcat stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/bellingcat/search}
   */
  public ApiResponse bellingcatSearch(BellingcatSearchParams params) {
    return bellingcatSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/bellingcat/search} with per-request options. */
  public ApiResponse bellingcatSearch(BellingcatSearchParams params, RequestOptions options) {
    return call("bellingcat_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Benzinga Article. Read one Benzinga story: headline, byline, timestamps, and paragraphs. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/benzinga/article}
   */
  public ApiResponse benzingaArticle(BenzingaArticleParams params) {
    return benzingaArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/benzinga/article} with per-request options. */
  public ApiResponse benzingaArticle(BenzingaArticleParams params, RequestOptions options) {
    return call("benzinga_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Benzinga Search. List Benzinga stories from the front page or a keyword. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/benzinga/search}
   */
  public ApiResponse benzingaSearch(BenzingaSearchParams params) {
    return benzingaSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/benzinga/search} with per-request options. */
  public ApiResponse benzingaSearch(BenzingaSearchParams params, RequestOptions options) {
    return call("benzinga_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Best Buy Product. Get a Best Buy US or Canada product page: title, price, brand, stock, images, categories and specs via browser rendering. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/bestbuy/product}
   */
  public ApiResponse bestbuyProduct(BestbuyProductParams params) {
    return bestbuyProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/bestbuy/product} with per-request options. */
  public ApiResponse bestbuyProduct(BestbuyProductParams params, RequestOptions options) {
    return call("bestbuy_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Best Buy Reviews. Get customer reviews for a Best Buy product URL: rating, review text, author, photos and pagination. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/bestbuy/product/reviews}
   */
  public ApiResponse bestbuyProductReviews(BestbuyProductReviewsParams params) {
    return bestbuyProductReviews(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/bestbuy/product/reviews} with per-request options. */
  public ApiResponse bestbuyProductReviews(BestbuyProductReviewsParams params, RequestOptions options) {
    return call("bestbuy_product_reviews", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Best Buy Search. Search Best Buy US or Canada by keyword or search URL. Returns product listings with price, rating and pagination via browser rendering. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/bestbuy/search}
   */
  public ApiResponse bestbuySearch(BestbuySearchParams params) {
    return bestbuySearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/bestbuy/search} with per-request options. */
  public ApiResponse bestbuySearch(BestbuySearchParams params, RequestOptions options) {
    return call("bestbuy_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * BetaList Search. Search BetaList startups by keyword or open a listing page. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/betalist/search}
   */
  public ApiResponse betalistSearch(BetalistSearchParams params) {
    return betalistSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/betalist/search} with per-request options. */
  public ApiResponse betalistSearch(BetalistSearchParams params, RequestOptions options) {
    return call("betalist_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * BetaList Startup. Get one BetaList startup, including its pitch, makers, and topics. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/betalist/startup}
   */
  public ApiResponse betalistStartup(BetalistStartupParams params) {
    return betalistStartup(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/betalist/startup} with per-request options. */
  public ApiResponse betalistStartup(BetalistStartupParams params, RequestOptions options) {
    return call("betalist_startup", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * BFM Économie Article. Read one BFM Économie story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/bfmtv/article}
   */
  public ApiResponse bfmtvArticle(BfmtvArticleParams params) {
    return bfmtvArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/bfmtv/article} with per-request options. */
  public ApiResponse bfmtvArticle(BfmtvArticleParams params, RequestOptions options) {
    return call("bfmtv_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * BFM Économie Search. List BFM Économie stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/bfmtv/search}
   */
  public ApiResponse bfmtvSearch(BfmtvSearchParams params) {
    return bfmtvSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/bfmtv/search} with per-request options. */
  public ApiResponse bfmtvSearch(BfmtvSearchParams params, RequestOptions options) {
    return call("bfmtv_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * B&amp;H Photo Video Product. Read a B&amp;H Photo Video product from its URL or id. Returns price, rating, specifications, and box contents. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/bhphotovideo/product}
   */
  public ApiResponse bhphotovideoProduct(BhphotovideoProductParams params) {
    return bhphotovideoProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/bhphotovideo/product} with per-request options. */
  public ApiResponse bhphotovideoProduct(BhphotovideoProductParams params, RequestOptions options) {
    return call("bhphotovideo_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * B&amp;H Photo Video Search. Search B&amp;H Photo Video by keyword or search URL. Returns BH numbers, dollar prices, and a next page URL. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/bhphotovideo/search}
   */
  public ApiResponse bhphotovideoSearch(BhphotovideoSearchParams params) {
    return bhphotovideoSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/bhphotovideo/search} with per-request options. */
  public ApiResponse bhphotovideoSearch(BhphotovideoSearchParams params, RequestOptions options) {
    return call("bhphotovideo_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * BigMat Product. One BigMat product. query is the full product URL. The country is read from the host. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/bigmat/product}
   */
  public ApiResponse bigmatProduct(BigmatProductParams params) {
    return bigmatProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/bigmat/product} with per-request options. */
  public ApiResponse bigmatProduct(BigmatProductParams params, RequestOptions options) {
    return call("bigmat_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * BigMat Search. Product search on the BigMat country sites. query is the keyword. region is fr, be, it, es, pt, or cz. page starts at 1. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/bigmat/search}
   */
  public ApiResponse bigmatSearch(BigmatSearchParams params) {
    return bigmatSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/bigmat/search} with per-request options. */
  public ApiResponse bigmatSearch(BigmatSearchParams params, RequestOptions options) {
    return call("bigmat_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Bild Article. Read one Bild story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/bild/article}
   */
  public ApiResponse bildArticle(BildArticleParams params) {
    return bildArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/bild/article} with per-request options. */
  public ApiResponse bildArticle(BildArticleParams params, RequestOptions options) {
    return call("bild_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Bild Search. List Bild stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/bild/search}
   */
  public ApiResponse bildSearch(BildSearchParams params) {
    return bildSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/bild/search} with per-request options. */
  public ApiResponse bildSearch(BildSearchParams params, RequestOptions options) {
    return call("bild_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Billboard Article. Read one Billboard story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/billboard/article}
   */
  public ApiResponse billboardArticle(BillboardArticleParams params) {
    return billboardArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/billboard/article} with per-request options. */
  public ApiResponse billboardArticle(BillboardArticleParams params, RequestOptions options) {
    return call("billboard_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Billboard Search. List Billboard stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/billboard/search}
   */
  public ApiResponse billboardSearch(BillboardSearchParams params) {
    return billboardSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/billboard/search} with per-request options. */
  public ApiResponse billboardSearch(BillboardSearchParams params, RequestOptions options) {
    return call("billboard_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Bing Search. Scrape real-time Bing search results with full control over location, language, and pagination. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/bing/search}
   */
  public ApiResponse bingSearch(BingSearchParams params) {
    return bingSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/bing/search} with per-request options. */
  public ApiResponse bingSearch(BingSearchParams params, RequestOptions options) {
    return call("bing_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * BioPharma Dive Article. Read one BioPharma Dive story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/biopharmadive/article}
   */
  public ApiResponse biopharmadiveArticle(BiopharmadiveArticleParams params) {
    return biopharmadiveArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/biopharmadive/article} with per-request options. */
  public ApiResponse biopharmadiveArticle(BiopharmadiveArticleParams params, RequestOptions options) {
    return call("biopharmadive_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * BioPharma Dive Search. List BioPharma Dive stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/biopharmadive/search}
   */
  public ApiResponse biopharmadiveSearch(BiopharmadiveSearchParams params) {
    return biopharmadiveSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/biopharmadive/search} with per-request options. */
  public ApiResponse biopharmadiveSearch(BiopharmadiveSearchParams params, RequestOptions options) {
    return call("biopharmadive_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Bitiba Product. Read one product from a live Bitiba shop, including the selected variant price and the pack list. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/bitiba/product}
   */
  public ApiResponse bitibaProduct(BitibaProductParams params) {
    return bitibaProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/bitiba/product} with per-request options. */
  public ApiResponse bitibaProduct(BitibaProductParams params, RequestOptions options) {
    return call("bitiba_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Bitiba Search. Search a live Bitiba country shop. Germany is the default. www.bitiba.com is closed and returns 400. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/bitiba/search}
   */
  public ApiResponse bitibaSearch(BitibaSearchParams params) {
    return bitibaSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/bitiba/search} with per-request options. */
  public ApiResponse bitibaSearch(BitibaSearchParams params, RequestOptions options) {
    return call("bitiba_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Bland Ad. One Bland ad. query is the full /til-solu/ URL from search. Prices stay in ISK. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/bland/ad}
   */
  public ApiResponse blandAd(BlandAdParams params) {
    return blandAd(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/bland/ad} with per-request options. */
  public ApiResponse blandAd(BlandAdParams params, RequestOptions options) {
    return call("bland_ad", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Bland Search. Classified ads on bland.is. query is a keyword such as iphone, or a full search URL. page starts at 1. Prices stay in ISK. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/bland/search}
   */
  public ApiResponse blandSearch(BlandSearchParams params) {
    return blandSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/bland/search} with per-request options. */
  public ApiResponse blandSearch(BlandSearchParams params, RequestOptions options) {
    return call("bland_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Bleacher Report Article. Read one Bleacher Report story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/bleacherreport/article}
   */
  public ApiResponse bleacherreportArticle(BleacherreportArticleParams params) {
    return bleacherreportArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/bleacherreport/article} with per-request options. */
  public ApiResponse bleacherreportArticle(BleacherreportArticleParams params, RequestOptions options) {
    return call("bleacherreport_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Bleacher Report Search. List Bleacher Report stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/bleacherreport/search}
   */
  public ApiResponse bleacherreportSearch(BleacherreportSearchParams params) {
    return bleacherreportSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/bleacherreport/search} with per-request options. */
  public ApiResponse bleacherreportSearch(BleacherreportSearchParams params, RequestOptions options) {
    return call("bleacherreport_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * BleepingComputer Article. Read one BleepingComputer story: headline, byline, timestamps, and paragraphs. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/bleepingcomputer/article}
   */
  public ApiResponse bleepingcomputerArticle(BleepingcomputerArticleParams params) {
    return bleepingcomputerArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/bleepingcomputer/article} with per-request options. */
  public ApiResponse bleepingcomputerArticle(BleepingcomputerArticleParams params, RequestOptions options) {
    return call("bleepingcomputer_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * BleepingComputer Search. List BleepingComputer stories from the front page or a keyword. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/bleepingcomputer/search}
   */
  public ApiResponse bleepingcomputerSearch(BleepingcomputerSearchParams params) {
    return bleepingcomputerSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/bleepingcomputer/search} with per-request options. */
  public ApiResponse bleepingcomputerSearch(BleepingcomputerSearchParams params, RequestOptions options) {
    return call("bleepingcomputer_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Blocket Ad. One Blocket classified. query is the full ad URL from a search result. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/blocket/ad}
   */
  public ApiResponse blocketAd(BlocketAdParams params) {
    return blocketAd(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/blocket/ad} with per-request options. */
  public ApiResponse blocketAd(BlocketAdParams params, RequestOptions options) {
    return call("blocket_ad", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Blocket Search. Blocket classifieds search. query is a keyword such as cykel, or a results URL. page starts at 1. Blocket Till salu, the general for-sale marketplace at /recommerce/forsale. Mobility, including cars, is not searched. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/blocket/search}
   */
  public ApiResponse blocketSearch(BlocketSearchParams params) {
    return blocketSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/blocket/search} with per-request options. */
  public ApiResponse blocketSearch(BlocketSearchParams params, RequestOptions options) {
    return call("blocket_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Bol Product. Read one bol.com product by URL or product id, in nl, be-nl, or be-fr. You get the selling price, the list price, and the seller. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/bol/product}
   */
  public ApiResponse bolProduct(BolProductParams params) {
    return bolProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/bol/product} with per-request options. */
  public ApiResponse bolProduct(BolProductParams params, RequestOptions options) {
    return call("bol_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Bol Search. Search bol.com by keyword. Region is nl, be-nl, or be-fr. Page the product cards. Sponsored ads can repeat across pages. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/bol/search}
   */
  public ApiResponse bolSearch(BolSearchParams params) {
    return bolSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/bol/search} with per-request options. */
  public ApiResponse bolSearch(BolSearchParams params, RequestOptions options) {
    return call("bol_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Booking Attraction Info. One Booking.com attraction page. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/booking/attraction/info}
   */
  public ApiResponse bookingAttractionInfo(BookingAttractionInfoParams params) {
    return bookingAttractionInfo(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/booking/attraction/info} with per-request options. */
  public ApiResponse bookingAttractionInfo(BookingAttractionInfoParams params, RequestOptions options) {
    return call("booking_attraction_info", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Booking Attraction Search. Things to do on Booking.com for a city or an attractions search URL. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/booking/attraction/search}
   */
  public ApiResponse bookingAttractionSearch(BookingAttractionSearchParams params) {
    return bookingAttractionSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/booking/attraction/search} with per-request options. */
  public ApiResponse bookingAttractionSearch(BookingAttractionSearchParams params, RequestOptions options) {
    return call("booking_attraction_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Booking Car Search. Car rental city rates and suppliers from Booking.com cars pages. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/booking/car/search}
   */
  public ApiResponse bookingCarSearch(BookingCarSearchParams params) {
    return bookingCarSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/booking/car/search} with per-request options. */
  public ApiResponse bookingCarSearch(BookingCarSearchParams params, RequestOptions options) {
    return call("booking_car_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Booking Countries. Booking.com country index with hotel counts. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/booking/destination/countries}
   */
  public ApiResponse bookingDestinationCountries(BookingDestinationCountriesParams params) {
    return bookingDestinationCountries(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/booking/destination/countries} with per-request options. */
  public ApiResponse bookingDestinationCountries(BookingDestinationCountriesParams params, RequestOptions options) {
    return call("booking_destination_countries", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Booking Destination. Booking hub for a country, region, city, district, landmark or airport URL. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/booking/destination/info}
   */
  public ApiResponse bookingDestinationInfo(BookingDestinationInfoParams params) {
    return bookingDestinationInfo(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/booking/destination/info} with per-request options. */
  public ApiResponse bookingDestinationInfo(BookingDestinationInfoParams params, RequestOptions options) {
    return call("booking_destination_info", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Booking Flight Search. Flight offers for an IATA pair such as PAR-LON, or a Booking flights URL. On an IATA pair, dates are optional. A flights URL is fetched as-is and dates are not applied. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/booking/flight/search}
   */
  public ApiResponse bookingFlightSearch(BookingFlightSearchParams params) {
    return bookingFlightSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/booking/flight/search} with per-request options. */
  public ApiResponse bookingFlightSearch(BookingFlightSearchParams params, RequestOptions options) {
    return call("booking_flight_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Booking Hotel Info. Property page: description, facilities, coordinates and photos for a Booking hotel URL. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/booking/hotel/info}
   */
  public ApiResponse bookingHotelInfo(BookingHotelInfoParams params) {
    return bookingHotelInfo(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/booking/hotel/info} with per-request options. */
  public ApiResponse bookingHotelInfo(BookingHotelInfoParams params, RequestOptions options) {
    return call("booking_hotel_info", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Booking Hotel Reviews. Guest comments for a Booking hotel URL. Featured reviews on the property page are used when the review list is not rendered. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/booking/hotel/reviews}
   */
  public ApiResponse bookingHotelReviews(BookingHotelReviewsParams params) {
    return bookingHotelReviews(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/booking/hotel/reviews} with per-request options. */
  public ApiResponse bookingHotelReviews(BookingHotelReviewsParams params, RequestOptions options) {
    return call("booking_hotel_reviews", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Booking Hotel Search. Search Booking.com stays by city name, or by a city, region, district, landmark, airport or search URL. A hotel page URL belongs on hotel info. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/booking/hotel/search}
   */
  public ApiResponse bookingHotelSearch(BookingHotelSearchParams params) {
    return bookingHotelSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/booking/hotel/search} with per-request options. */
  public ApiResponse bookingHotelSearch(BookingHotelSearchParams params, RequestOptions options) {
    return call("booking_hotel_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Booking Location Search. Autocomplete a place name, or a Booking city URL such as https://www.booking.com/city/fr/paris.fr.html. The URL is read as the place name. return_page_source is not supported and returns 400. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/booking/location/search}
   */
  public ApiResponse bookingLocationSearch(BookingLocationSearchParams params) {
    return bookingLocationSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/booking/location/search} with per-request options. */
  public ApiResponse bookingLocationSearch(BookingLocationSearchParams params, RequestOptions options) {
    return call("booking_location_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Boulanger Product. Read one Boulanger product from its URL or product id. You get price, brand, rating, seller, and specifications. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/boulanger/product}
   */
  public ApiResponse boulangerProduct(BoulangerProductParams params) {
    return boulangerProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/boulanger/product} with per-request options. */
  public ApiResponse boulangerProduct(BoulangerProductParams params, RequestOptions options) {
    return call("boulanger_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Boulanger Search. Search Boulanger by keyword and page the product grid. Cards include price, brand, seller, and the product URL. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/boulanger/search}
   */
  public ApiResponse boulangerSearch(BoulangerSearchParams params) {
    return boulangerSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/boulanger/search} with per-request options. */
  public ApiResponse boulangerSearch(BoulangerSearchParams params, RequestOptions options) {
    return call("boulanger_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Boursier.com Article. Read one Boursier.com story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/boursier/article}
   */
  public ApiResponse boursierArticle(BoursierArticleParams params) {
    return boursierArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/boursier/article} with per-request options. */
  public ApiResponse boursierArticle(BoursierArticleParams params, RequestOptions options) {
    return call("boursier_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Boursier.com Search. List Boursier.com stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/boursier/search}
   */
  public ApiResponse boursierSearch(BoursierSearchParams params) {
    return boursierSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/boursier/search} with per-request options. */
  public ApiResponse boursierSearch(BoursierSearchParams params, RequestOptions options) {
    return call("boursier_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Boursorama Article. Read one Boursorama story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/boursorama/article}
   */
  public ApiResponse boursoramaArticle(BoursoramaArticleParams params) {
    return boursoramaArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/boursorama/article} with per-request options. */
  public ApiResponse boursoramaArticle(BoursoramaArticleParams params, RequestOptions options) {
    return call("boursorama_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Boursorama Search. List Boursorama stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/boursorama/search}
   */
  public ApiResponse boursoramaSearch(BoursoramaSearchParams params) {
    return boursoramaSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/boursorama/search} with per-request options. */
  public ApiResponse boursoramaSearch(BoursoramaSearchParams params, RequestOptions options) {
    return call("boursorama_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Brave Search. Access the Brave search engine results directly through our efficient Piloterr service for reliable data scraping. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/brave/search}
   */
  public ApiResponse braveSearch(BraveSearchParams params) {
    return braveSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/brave/search} with per-request options. */
  public ApiResponse braveSearch(BraveSearchParams params, RequestOptions options) {
    return call("brave_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Breaking Defense Article. Read one Breaking Defense story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/breakingdefense/article}
   */
  public ApiResponse breakingdefenseArticle(BreakingdefenseArticleParams params) {
    return breakingdefenseArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/breakingdefense/article} with per-request options. */
  public ApiResponse breakingdefenseArticle(BreakingdefenseArticleParams params, RequestOptions options) {
    return call("breakingdefense_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Breaking Defense Search. List Breaking Defense stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/breakingdefense/search}
   */
  public ApiResponse breakingdefenseSearch(BreakingdefenseSearchParams params) {
    return breakingdefenseSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/breakingdefense/search} with per-request options. */
  public ApiResponse breakingdefenseSearch(BreakingdefenseSearchParams params, RequestOptions options) {
    return call("breakingdefense_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * BrickLink Product. Read one BrickLink catalog item. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/bricklink/product}
   */
  public ApiResponse bricklinkProduct(BricklinkProductParams params) {
    return bricklinkProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/bricklink/product} with per-request options. */
  public ApiResponse bricklinkProduct(BricklinkProductParams params, RequestOptions options) {
    return call("bricklink_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * BrickLink Search. Search the BrickLink catalog. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/bricklink/search}
   */
  public ApiResponse bricklinkSearch(BricklinkSearchParams params) {
    return bricklinkSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/bricklink/search} with per-request options. */
  public ApiResponse bricklinkSearch(BricklinkSearchParams params, RequestOptions options) {
    return call("bricklink_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Brickwatch Search. Search Brickwatch France in English and return set cards with the current price. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/brickwatch/search}
   */
  public ApiResponse brickwatchSearch(BrickwatchSearchParams params) {
    return brickwatchSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/brickwatch/search} with per-request options. */
  public ApiResponse brickwatchSearch(BrickwatchSearchParams params, RequestOptions options) {
    return call("brickwatch_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Brickwatch Set. Read a Brickwatch set, including the current price, the Lego retail price, and retailer offers. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/brickwatch/set}
   */
  public ApiResponse brickwatchSet(BrickwatchSetParams params) {
    return brickwatchSet(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/brickwatch/set} with per-request options. */
  public ApiResponse brickwatchSet(BrickwatchSetParams params, RequestOptions options) {
    return call("brickwatch_set", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Brico Dépôt Product. Read one Brico Dépôt product from its product URL. You get price, brand, SKU, and availability. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/bricodepot/product}
   */
  public ApiResponse bricodepotProduct(BricodepotProductParams params) {
    return bricodepotProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/bricodepot/product} with per-request options. */
  public ApiResponse bricodepotProduct(BricodepotProductParams params, RequestOptions options) {
    return call("bricodepot_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Brico Dépôt Search. Search Brico Dépôt with a /produits/ listing URL, not a keyword box. Page 2 is the same path with /2 at the end. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/bricodepot/search}
   */
  public ApiResponse bricodepotSearch(BricodepotSearchParams params) {
    return bricodepotSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/bricodepot/search} with per-request options. */
  public ApiResponse bricodepotSearch(BricodepotSearchParams params, RequestOptions options) {
    return call("bricodepot_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Bricorama Product. Read one Bricorama product from its URL. You get price, brand, and the product details. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/bricorama/product}
   */
  public ApiResponse bricoramaProduct(BricoramaProductParams params) {
    return bricoramaProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/bricorama/product} with per-request options. */
  public ApiResponse bricoramaProduct(BricoramaProductParams params, RequestOptions options) {
    return call("bricorama_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Bricorama Search. Search Bricorama by keyword or search URL and page the home-improvement grid. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/bricorama/search}
   */
  public ApiResponse bricoramaSearch(BricoramaSearchParams params) {
    return bricoramaSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/bricorama/search} with per-request options. */
  public ApiResponse bricoramaSearch(BricoramaSearchParams params, RequestOptions options) {
    return call("bricorama_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Business Insider Article. Read one Business Insider story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/businessinsider/article}
   */
  public ApiResponse businessinsiderArticle(BusinessinsiderArticleParams params) {
    return businessinsiderArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/businessinsider/article} with per-request options. */
  public ApiResponse businessinsiderArticle(BusinessinsiderArticleParams params, RequestOptions options) {
    return call("businessinsider_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Business Insider Search. List Business Insider stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/businessinsider/search}
   */
  public ApiResponse businessinsiderSearch(BusinessinsiderSearchParams params) {
    return businessinsiderSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/businessinsider/search} with per-request options. */
  public ApiResponse businessinsiderSearch(BusinessinsiderSearchParams params, RequestOptions options) {
    return call("businessinsider_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Canary Media Article. Read one Canary Media story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/canarymedia/article}
   */
  public ApiResponse canarymediaArticle(CanarymediaArticleParams params) {
    return canarymediaArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/canarymedia/article} with per-request options. */
  public ApiResponse canarymediaArticle(CanarymediaArticleParams params, RequestOptions options) {
    return call("canarymedia_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Canary Media Search. List Canary Media stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/canarymedia/search}
   */
  public ApiResponse canarymediaSearch(CanarymediaSearchParams params) {
    return canarymediaSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/canarymedia/search} with per-request options. */
  public ApiResponse canarymediaSearch(CanarymediaSearchParams params, RequestOptions options) {
    return call("canarymedia_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Capital Article. Read one Capital story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/capital/article}
   */
  public ApiResponse capitalArticle(CapitalArticleParams params) {
    return capitalArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/capital/article} with per-request options. */
  public ApiResponse capitalArticle(CapitalArticleParams params, RequestOptions options) {
    return call("capital_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Capital Search. List Capital stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/capital/search}
   */
  public ApiResponse capitalSearch(CapitalSearchParams params) {
    return capitalSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/capital/search} with per-request options. */
  public ApiResponse capitalSearch(CapitalSearchParams params, RequestOptions options) {
    return call("capital_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Capterra Reviews. Reviews for one Capterra product. query is the product URL, for example https://www.capterra.com/p/211559/Trello/, or the numeric product id. page starts at 1. Each result has title, date, reviewer_name, reviewer_role, reviewer_usage_durat… Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/capterra/reviews}
   */
  public ApiResponse capterraReviews(CapterraReviewsParams params) {
    return capterraReviews(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/capterra/reviews} with per-request options. */
  public ApiResponse capterraReviews(CapterraReviewsParams params, RequestOptions options) {
    return call("capterra_reviews", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Capterra Search. Products listed in one Capterra category. query is the category slug, for example project-management-software, or the category URL. page starts at 1. Each result has product_id, name, url, reviews_url, logo, rating, review_count, rating_br… Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/capterra/search}
   */
  public ApiResponse capterraSearch(CapterraSearchParams params) {
    return capterraSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/capterra/search} with per-request options. */
  public ApiResponse capterraSearch(CapterraSearchParams params, RequestOptions options) {
    return call("capterra_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Carnival Search. List Carnival cruise itineraries from the cruise search page: ship, ports, starting fare, and duration. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/carnival/search}
   */
  public ApiResponse carnivalSearch(CarnivalSearchParams params) {
    return carnivalSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/carnival/search} with per-request options. */
  public ApiResponse carnivalSearch(CarnivalSearchParams params, RequestOptions options) {
    return call("carnival_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Carrefour Product. Read one Carrefour.fr product from its page URL. Every product returns the same keys: price, brand, pack size, Nutriscore, categories, unit price, and customer reviews. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/carrefour/product}
   */
  public ApiResponse carrefourProduct(CarrefourProductParams params) {
    return carrefourProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/carrefour/product} with per-request options. */
  public ApiResponse carrefourProduct(CarrefourProductParams params, RequestOptions options) {
    return call("carrefour_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Carrefour Search. Search for products on Carrefour by keyword or URL, returning structured listings with prices, ratings, and pagination. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/carrefour/search}
   */
  public ApiResponse carrefourSearch(CarrefourSearchParams params) {
    return carrefourSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/carrefour/search} with per-request options. */
  public ApiResponse carrefourSearch(CarrefourSearchParams params, RequestOptions options) {
    return call("carrefour_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Carrefour Suggest. Get product suggestions from Carrefour by keyword or EAN, returning matching products with pricing, availability, and product details. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/carrefour/suggest}
   */
  public ApiResponse carrefourSuggest(CarrefourSuggestParams params) {
    return carrefourSuggest(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/carrefour/suggest} with per-request options. */
  public ApiResponse carrefourSuggest(CarrefourSuggestParams params, RequestOptions options) {
    return call("carrefour_suggest", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Castorama Product. Read one Castorama product from its URL. You get price, brand, and specifications. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/castorama/product}
   */
  public ApiResponse castoramaProduct(CastoramaProductParams params) {
    return castoramaProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/castorama/product} with per-request options. */
  public ApiResponse castoramaProduct(CastoramaProductParams params, RequestOptions options) {
    return call("castorama_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Castorama Search. Search Castorama by keyword or search URL and page the DIY listings. Cards include title, price, and product link. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/castorama/search}
   */
  public ApiResponse castoramaSearch(CastoramaSearchParams params) {
    return castoramaSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/castorama/search} with per-request options. */
  public ApiResponse castoramaSearch(CastoramaSearchParams params, RequestOptions options) {
    return call("castorama_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * CBS News Article. Read one CBS News story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/cbsnews/article}
   */
  public ApiResponse cbsnewsArticle(CbsnewsArticleParams params) {
    return cbsnewsArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/cbsnews/article} with per-request options. */
  public ApiResponse cbsnewsArticle(CbsnewsArticleParams params, RequestOptions options) {
    return call("cbsnews_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * CBS News Search. List CBS News stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/cbsnews/search}
   */
  public ApiResponse cbsnewsSearch(CbsnewsSearchParams params) {
    return cbsnewsSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/cbsnews/search} with per-request options. */
  public ApiResponse cbsnewsSearch(CbsnewsSearchParams params, RequestOptions options) {
    return call("cbsnews_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * CBS Sports Article. Read one CBS Sports story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/cbssports/article}
   */
  public ApiResponse cbssportsArticle(CbssportsArticleParams params) {
    return cbssportsArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/cbssports/article} with per-request options. */
  public ApiResponse cbssportsArticle(CbssportsArticleParams params, RequestOptions options) {
    return call("cbssports_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * CBS Sports Search. List CBS Sports stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/cbssports/search}
   */
  public ApiResponse cbssportsSearch(CbssportsSearchParams params) {
    return cbssportsSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/cbssports/search} with per-request options. */
  public ApiResponse cbssportsSearch(CbssportsSearchParams params, RequestOptions options) {
    return call("cbssports_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Cdiscount Product. Extract full product details from a Cdiscount product page, including price, seller, ratings, specifications, and offers. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/cdiscount/product}
   */
  public ApiResponse cdiscountProduct(CdiscountProductParams params) {
    return cdiscountProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/cdiscount/product} with per-request options. */
  public ApiResponse cdiscountProduct(CdiscountProductParams params, RequestOptions options) {
    return call("cdiscount_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Cdiscount Product Offer. Retrieve all marketplace seller offers for a Cdiscount product, including prices, seller ratings, shipping costs, and availability. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/cdiscount/product/offer}
   */
  public ApiResponse cdiscountProductOffer(CdiscountProductOfferParams params) {
    return cdiscountProductOffer(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/cdiscount/product/offer} with per-request options. */
  public ApiResponse cdiscountProductOffer(CdiscountProductOfferParams params, RequestOptions options) {
    return call("cdiscount_product_offer", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Cdiscount Search. Extract product listings from Cdiscount search results or category pages for market intelligence and competitive analysis. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/cdiscount/search}
   */
  public ApiResponse cdiscountSearch(CdiscountSearchParams params) {
    return cdiscountSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/cdiscount/search} with per-request options. */
  public ApiResponse cdiscountSearch(CdiscountSearchParams params, RequestOptions options) {
    return call("cdiscount_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Celebrity Cruises Search. Search Celebrity Cruises sailings from a listing URL or a search filter. locale selects the market. Each sailing includes the ship, nights, departure port, ports of call, and the average price per person. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/celebritycruises/search}
   */
  public ApiResponse celebritycruisesSearch(CelebritycruisesSearchParams params) {
    return celebritycruisesSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/celebritycruises/search} with per-request options. */
  public ApiResponse celebritycruisesSearch(CelebritycruisesSearchParams params, RequestOptions options) {
    return call("celebritycruises_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Centris Property. Read one Centris property from its URL or listing id. You get price, address, rooms, and the broker. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/centris/property}
   */
  public ApiResponse centrisProperty(CentrisPropertyParams params) {
    return centrisProperty(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/centris/property} with per-request options. */
  public ApiResponse centrisProperty(CentrisPropertyParams params, RequestOptions options) {
    return call("centris_property", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Centris Search. Search Centris listings by city or by a full results URL. Use the English or French path. Page through properties for sale. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/centris/search}
   */
  public ApiResponse centrisSearch(CentrisSearchParams params) {
    return centrisSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/centris/search} with per-request options. */
  public ApiResponse centrisSearch(CentrisSearchParams params, RequestOptions options) {
    return call("centris_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * CFNEWS Immo Article. Read one CFNEWS Immo story: headline, section, byline, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/cfnewsimmo/article}
   */
  public ApiResponse cfnewsimmoArticle(CfnewsimmoArticleParams params) {
    return cfnewsimmoArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/cfnewsimmo/article} with per-request options. */
  public ApiResponse cfnewsimmoArticle(CfnewsimmoArticleParams params, RequestOptions options) {
    return call("cfnewsimmo_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * CFNEWS Immo Search. List CFNEWS Immo stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/cfnewsimmo/search}
   */
  public ApiResponse cfnewsimmoSearch(CfnewsimmoSearchParams params) {
    return cfnewsimmoSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/cfnewsimmo/search} with per-request options. */
  public ApiResponse cfnewsimmoSearch(CfnewsimmoSearchParams params, RequestOptions options) {
    return call("cfnewsimmo_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * CFO Dive Article. Read one CFO Dive story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/cfodive/article}
   */
  public ApiResponse cfodiveArticle(CfodiveArticleParams params) {
    return cfodiveArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/cfodive/article} with per-request options. */
  public ApiResponse cfodiveArticle(CfodiveArticleParams params, RequestOptions options) {
    return call("cfodive_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * CFO Dive Search. List CFO Dive stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/cfodive/search}
   */
  public ApiResponse cfodiveSearch(CfodiveSearchParams params) {
    return cfodiveSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/cfodive/search} with per-request options. */
  public ApiResponse cfodiveSearch(CfodiveSearchParams params, RequestOptions options) {
    return call("cfodive_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Challenges Article. Read one Challenges story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/challenges/article}
   */
  public ApiResponse challengesArticle(ChallengesArticleParams params) {
    return challengesArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/challenges/article} with per-request options. */
  public ApiResponse challengesArticle(ChallengesArticleParams params, RequestOptions options) {
    return call("challenges_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Challenges Search. List Challenges stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/challenges/search}
   */
  public ApiResponse challengesSearch(ChallengesSearchParams params) {
    return challengesSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/challenges/search} with per-request options. */
  public ApiResponse challengesSearch(ChallengesSearchParams params, RequestOptions options) {
    return call("challenges_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Chewy Product. Read one Chewy product by URL or numeric id. The default mode is expert and returns the historical product cache. simple returns one snake_case product. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/chewy/product}
   */
  public ApiResponse chewyProduct(ChewyProductParams params) {
    return chewyProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/chewy/product} with per-request options. */
  public ApiResponse chewyProduct(ChewyProductParams params, RequestOptions options) {
    return call("chewy_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Chewy Search. Search Chewy by keyword or listing URL. The default mode is expert and returns the historical listing objects. simple returns short snake_case cards. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/chewy/search}
   */
  public ApiResponse chewySearch(ChewySearchParams params) {
    return chewySearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/chewy/search} with per-request options. */
  public ApiResponse chewySearch(ChewySearchParams params, RequestOptions options) {
    return call("chewy_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Chrono24 Product. Read a Chrono24 listing. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/chrono24/product}
   */
  public ApiResponse chrono24Product(Chrono24ProductParams params) {
    return chrono24Product(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/chrono24/product} with per-request options. */
  public ApiResponse chrono24Product(Chrono24ProductParams params, RequestOptions options) {
    return call("chrono24_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Chrono24 Search. Search Chrono24 listings by keyword and watch filters. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/chrono24/search}
   */
  public ApiResponse chrono24Search(Chrono24SearchParams params) {
    return chrono24Search(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/chrono24/search} with per-request options. */
  public ApiResponse chrono24Search(Chrono24SearchParams params, RequestOptions options) {
    return call("chrono24_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Clarín Article. Read one Clarín story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/clarin/article}
   */
  public ApiResponse clarinArticle(ClarinArticleParams params) {
    return clarinArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/clarin/article} with per-request options. */
  public ApiResponse clarinArticle(ClarinArticleParams params, RequestOptions options) {
    return call("clarin_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Clarín Search. List Clarín stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/clarin/search}
   */
  public ApiResponse clarinSearch(ClarinSearchParams params) {
    return clarinSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/clarin/search} with per-request options. */
  public ApiResponse clarinSearch(ClarinSearchParams params, RequestOptions options) {
    return call("clarin_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * ClearedJobs Job. Fetch one cleared job by its URL or by a slug that ends in the numeric id. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/clearedjobs/job}
   */
  public ApiResponse clearedjobsJob(ClearedjobsJobParams params) {
    return clearedjobsJob(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/clearedjobs/job} with per-request options. */
  public ApiResponse clearedjobsJob(ClearedjobsJobParams params, RequestOptions options) {
    return call("clearedjobs_job", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * ClearedJobs Search. Search cleared jobs by keyword. Only the first HTML page is available, so pagination.next is null and page 2 returns 404. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/clearedjobs/search}
   */
  public ApiResponse clearedjobsSearch(ClearedjobsSearchParams params) {
    return clearedjobsSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/clearedjobs/search} with per-request options. */
  public ApiResponse clearedjobsSearch(ClearedjobsSearchParams params, RequestOptions options) {
    return call("clearedjobs_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Climate Home News Article. Read one Climate Home News story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/climatehome/article}
   */
  public ApiResponse climatehomeArticle(ClimatehomeArticleParams params) {
    return climatehomeArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/climatehome/article} with per-request options. */
  public ApiResponse climatehomeArticle(ClimatehomeArticleParams params, RequestOptions options) {
    return call("climatehome_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Climate Home News Search. List Climate Home News stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/climatehome/search}
   */
  public ApiResponse climatehomeSearch(ClimatehomeSearchParams params) {
    return climatehomeSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/climatehome/search} with per-request options. */
  public ApiResponse climatehomeSearch(ClimatehomeSearchParams params, RequestOptions options) {
    return call("climatehome_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * CNA Article. Read one CNA story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/cna/article}
   */
  public ApiResponse cnaArticle(CnaArticleParams params) {
    return cnaArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/cna/article} with per-request options. */
  public ApiResponse cnaArticle(CnaArticleParams params, RequestOptions options) {
    return call("cna_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * CNA Search. List CNA stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/cna/search}
   */
  public ApiResponse cnaSearch(CnaSearchParams params) {
    return cnaSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/cna/search} with per-request options. */
  public ApiResponse cnaSearch(CnaSearchParams params, RequestOptions options) {
    return call("cna_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * CNBC Article. Read one CNBC story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/cnbc/article}
   */
  public ApiResponse cnbcArticle(CnbcArticleParams params) {
    return cnbcArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/cnbc/article} with per-request options. */
  public ApiResponse cnbcArticle(CnbcArticleParams params, RequestOptions options) {
    return call("cnbc_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * CNBC Search. List CNBC stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/cnbc/search}
   */
  public ApiResponse cnbcSearch(CnbcSearchParams params) {
    return cnbcSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/cnbc/search} with per-request options. */
  public ApiResponse cnbcSearch(CnbcSearchParams params, RequestOptions options) {
    return call("cnbc_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * CNN Article. Read one CNN story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/cnn/article}
   */
  public ApiResponse cnnArticle(CnnArticleParams params) {
    return cnnArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/cnn/article} with per-request options. */
  public ApiResponse cnnArticle(CnnArticleParams params, RequestOptions options) {
    return call("cnn_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * CNN Search. List CNN stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/cnn/search}
   */
  public ApiResponse cnnSearch(CnnSearchParams params) {
    return cnnSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/cnn/search} with per-request options. */
  public ApiResponse cnnSearch(CnnSearchParams params, RequestOptions options) {
    return call("cnn_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Cointelegraph Article. Read one Cointelegraph story. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/cointelegraph/article}
   */
  public ApiResponse cointelegraphArticle(CointelegraphArticleParams params) {
    return cointelegraphArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/cointelegraph/article} with per-request options. */
  public ApiResponse cointelegraphArticle(CointelegraphArticleParams params, RequestOptions options) {
    return call("cointelegraph_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Cointelegraph Search. List Cointelegraph stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/cointelegraph/search}
   */
  public ApiResponse cointelegraphSearch(CointelegraphSearchParams params) {
    return cointelegraphSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/cointelegraph/search} with per-request options. */
  public ApiResponse cointelegraphSearch(CointelegraphSearchParams params, RequestOptions options) {
    return call("cointelegraph_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Company Database. Retrieve comprehensive company data including financials, technologies, social profiles, and location by domain name. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/company}
   */
  public ApiResponse company(CompanyParams params) {
    return company(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/company} with per-request options. */
  public ApiResponse company(CompanyParams params, RequestOptions options) {
    return call("company", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Coolblue Product. Read one Coolblue product by article id or product URL, in the region of that shop. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/coolblue/product}
   */
  public ApiResponse coolblueProduct(CoolblueProductParams params) {
    return coolblueProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/coolblue/product} with per-request options. */
  public ApiResponse coolblueProduct(CoolblueProductParams params, RequestOptions options) {
    return call("coolblue_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Coolblue Search. Search Coolblue with a product keyword. Region defaults to Belgium. Also use nl or de. Page through product cards. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/coolblue/search}
   */
  public ApiResponse coolblueSearch(CoolblueSearchParams params) {
    return coolblueSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/coolblue/search} with per-request options. */
  public ApiResponse coolblueSearch(CoolblueSearchParams params, RequestOptions options) {
    return call("coolblue_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Coolshop Product. One product on www.coolshop.is, the Iceland shop. query is the full product URL. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/coolshop/product}
   */
  public ApiResponse coolshopProduct(CoolshopProductParams params) {
    return coolshopProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/coolshop/product} with per-request options. */
  public ApiResponse coolshopProduct(CoolshopProductParams params, RequestOptions options) {
    return call("coolshop_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Coolshop Search. Product search on www.coolshop.is, the Iceland shop. query is keywords such as lego, or a full search URL. page starts at 1. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/coolshop/search}
   */
  public ApiResponse coolshopSearch(CoolshopSearchParams params) {
    return coolshopSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/coolshop/search} with per-request options. */
  public ApiResponse coolshopSearch(CoolshopSearchParams params, RequestOptions options) {
    return call("coolshop_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Copart Lot. Copart Lot API: retrieve structured auction lot data by lot number or URL. Specs, damage, bids, photos, yard location and sale status across regional Copart sites. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/copart/lot}
   */
  public ApiResponse copartLot(CopartLotParams params) {
    return copartLot(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/copart/lot} with per-request options. */
  public ApiResponse copartLot(CopartLotParams params, RequestOptions options) {
    return call("copart_lot", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Copart Search. Copart Search API: search auction lots by keyword or URL across Copart regional sites. Returns lot listings and pagination. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/copart/search}
   */
  public ApiResponse copartSearch(CopartSearchParams params) {
    return copartSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/copart/search} with per-request options. */
  public ApiResponse copartSearch(CopartSearchParams params, RequestOptions options) {
    return call("copart_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Corriere della Sera Article. Read one Corriere della Sera story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/corriere/article}
   */
  public ApiResponse corriereArticle(CorriereArticleParams params) {
    return corriereArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/corriere/article} with per-request options. */
  public ApiResponse corriereArticle(CorriereArticleParams params, RequestOptions options) {
    return call("corriere_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Corriere della Sera Search. List Corriere della Sera stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/corriere/search}
   */
  public ApiResponse corriereSearch(CorriereSearchParams params) {
    return corriereSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/corriere/search} with per-request options. */
  public ApiResponse corriereSearch(CorriereSearchParams params, RequestOptions options) {
    return call("corriere_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Costa Crociere Search. Search Costa Crociere sailings for one market. A port keyword prefers the embark port. Each sailing includes the ship, dates, ports, and the public per-person price in that market's currency. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/costacrociere/search}
   */
  public ApiResponse costacrociereSearch(CostacrociereSearchParams params) {
    return costacrociereSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/costacrociere/search} with per-request options. */
  public ApiResponse costacrociereSearch(CostacrociereSearchParams params, RequestOptions options) {
    return call("costacrociere_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Costco Product. Costco Product API: fetch full product page data from a product ID or URL across regional Costco sites. Returns pricing, availability, ratings, images and breadcrumbs via browser rendering. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/costco/product}
   */
  public ApiResponse costcoProduct(CostcoProductParams params) {
    return costcoProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/costco/product} with per-request options. */
  public ApiResponse costcoProduct(CostcoProductParams params, RequestOptions options) {
    return call("costco_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Costco Search. Costco Search API: search product listings by keyword or URL across 13 regional Costco sites. Returns prices, availability, review counts and pagination via browser rendering. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/costco/search}
   */
  public ApiResponse costcoSearch(CostcoSearchParams params) {
    return costcoSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/costco/search} with per-request options. */
  public ApiResponse costcoSearch(CostcoSearchParams params, RequestOptions options) {
    return call("costco_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Courthouse News Article. Read one Courthouse News story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/courthousenews/article}
   */
  public ApiResponse courthousenewsArticle(CourthousenewsArticleParams params) {
    return courthousenewsArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/courthousenews/article} with per-request options. */
  public ApiResponse courthousenewsArticle(CourthousenewsArticleParams params, RequestOptions options) {
    return call("courthousenews_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Courthouse News Search. List Courthouse News stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/courthousenews/search}
   */
  public ApiResponse courthousenewsSearch(CourthousenewsSearchParams params) {
    return courthousenewsSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/courthousenews/search} with per-request options. */
  public ApiResponse courthousenewsSearch(CourthousenewsSearchParams params, RequestOptions options) {
    return call("courthousenews_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Craigslist Ad. Read one Craigslist ad, including its price, location, posted time, description, and images. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/craigslist/ad}
   */
  public ApiResponse craigslistAd(CraigslistAdParams params) {
    return craigslistAd(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/craigslist/ad} with per-request options. */
  public ApiResponse craigslistAd(CraigslistAdParams params, RequestOptions options) {
    return call("craigslist_ad", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Craigslist Search. List Craigslist ads on a city board. A keyword opens the New York for-sale board. A full Craigslist URL is used as given. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/craigslist/search}
   */
  public ApiResponse craigslistSearch(CraigslistSearchParams params) {
    return craigslistSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/craigslist/search} with per-request options. */
  public ApiResponse craigslistSearch(CraigslistSearchParams params, RequestOptions options) {
    return call("craigslist_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Crunchbase Company Info. Convert URLs into detailed Crunchbase profiles for immediate company insights. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/crunchbase/company/info}
   */
  public ApiResponse crunchbaseCompanyInfo(CrunchbaseCompanyInfoParams params) {
    return crunchbaseCompanyInfo(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/crunchbase/company/info} with per-request options. */
  public ApiResponse crunchbaseCompanyInfo(CrunchbaseCompanyInfoParams params, RequestOptions options) {
    return call("crunchbase_company_info", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Crunchbase Event. Retrieve detailed Crunchbase event profiles with speakers, sponsors, exhibitors, and press timelines. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/crunchbase/event}
   */
  public ApiResponse crunchbaseEvent(CrunchbaseEventParams params) {
    return crunchbaseEvent(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/crunchbase/event} with per-request options. */
  public ApiResponse crunchbaseEvent(CrunchbaseEventParams params, RequestOptions options) {
    return call("crunchbase_event", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Crunchbase Funding Round. Retrieve full details of a specific Crunchbase funding round including investors and press timeline. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/crunchbase/funding_round}
   */
  public ApiResponse crunchbaseFundingRound(CrunchbaseFundingRoundParams params) {
    return crunchbaseFundingRound(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/crunchbase/funding_round} with per-request options. */
  public ApiResponse crunchbaseFundingRound(CrunchbaseFundingRoundParams params, RequestOptions options) {
    return call("crunchbase_funding_round", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Crunchbase Funding Rounds. Monitor funding history and financial milestones of companies with Crunchbase data. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/crunchbase/funding_rounds}
   */
  public ApiResponse crunchbaseFundingRounds(CrunchbaseFundingRoundsParams params) {
    return crunchbaseFundingRounds(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/crunchbase/funding_rounds} with per-request options. */
  public ApiResponse crunchbaseFundingRounds(CrunchbaseFundingRoundsParams params, RequestOptions options) {
    return call("crunchbase_funding_rounds", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Crunchbase People Info. Retrieve detailed Crunchbase profiles for individuals including career history, investments, and board positions. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/crunchbase/people/info}
   */
  public ApiResponse crunchbasePeopleInfo(CrunchbasePeopleInfoParams params) {
    return crunchbasePeopleInfo(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/crunchbase/people/info} with per-request options. */
  public ApiResponse crunchbasePeopleInfo(CrunchbasePeopleInfoParams params, RequestOptions options) {
    return call("crunchbase_people_info", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Crunchbase Search. Search Crunchbase for companies and people by keyword and retrieve their profiles and Crunchbase identifiers. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/crunchbase/search}
   */
  public ApiResponse crunchbaseSearch(CrunchbaseSearchParams params) {
    return crunchbaseSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/crunchbase/search} with per-request options. */
  public ApiResponse crunchbaseSearch(CrunchbaseSearchParams params, RequestOptions options) {
    return call("crunchbase_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Cultura Product. Read one Cultura product from its URL or SKU. You get price, EAN, seller, condition, and stock wording. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/cultura/product}
   */
  public ApiResponse culturaProduct(CulturaProductParams params) {
    return culturaProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/cultura/product} with per-request options. */
  public ApiResponse culturaProduct(CulturaProductParams params, RequestOptions options) {
    return call("cultura_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Cultura Search. Search Cultura by keyword and page through books, games, and culture products. Cards include title, price, availability, and the product link. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/cultura/search}
   */
  public ApiResponse culturaSearch(CulturaSearchParams params) {
    return culturaSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/cultura/search} with per-request options. */
  public ApiResponse culturaSearch(CulturaSearchParams params, RequestOptions options) {
    return call("cultura_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * CyberScoop Article. Read one CyberScoop story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/cyberscoop/article}
   */
  public ApiResponse cyberscoopArticle(CyberscoopArticleParams params) {
    return cyberscoopArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/cyberscoop/article} with per-request options. */
  public ApiResponse cyberscoopArticle(CyberscoopArticleParams params, RequestOptions options) {
    return call("cyberscoop_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * CyberScoop Search. List CyberScoop stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/cyberscoop/search}
   */
  public ApiResponse cyberscoopSearch(CyberscoopSearchParams params) {
    return cyberscoopSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/cyberscoop/search} with per-request options. */
  public ApiResponse cyberscoopSearch(CyberscoopSearchParams params, RequestOptions options) {
    return call("cyberscoop_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Cybersecurity Dive Article. Read one Cybersecurity Dive story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/cybersecuritydive/article}
   */
  public ApiResponse cybersecuritydiveArticle(CybersecuritydiveArticleParams params) {
    return cybersecuritydiveArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/cybersecuritydive/article} with per-request options. */
  public ApiResponse cybersecuritydiveArticle(CybersecuritydiveArticleParams params, RequestOptions options) {
    return call("cybersecuritydive_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Cybersecurity Dive Search. List Cybersecurity Dive stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/cybersecuritydive/search}
   */
  public ApiResponse cybersecuritydiveSearch(CybersecuritydiveSearchParams params) {
    return cybersecuritydiveSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/cybersecuritydive/search} with per-request options. */
  public ApiResponse cybersecuritydiveSearch(CybersecuritydiveSearchParams params, RequestOptions options) {
    return call("cybersecuritydive_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Daft Property. One daft.ie property. query is the full property URL, the url field from a search result. The object adds description, images, seller_phone, shortcode, and state to the search card. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/daft/property}
   */
  public ApiResponse daftProperty(DaftPropertyParams params) {
    return daftProperty(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/daft/property} with per-request options. */
  public ApiResponse daftProperty(DaftPropertyParams params, RequestOptions options) {
    return call("daft_property", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Daft Search. Property listings on daft.ie. query is a location slug such as ireland or dublin, or a full results URL. section is sale, rent, share, new, commercial_sale, or commercial_rent. page starts at 1. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/daft/search}
   */
  public ApiResponse daftSearch(DaftSearchParams params) {
    return daftSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/daft/search} with per-request options. */
  public ApiResponse daftSearch(DaftSearchParams params, RequestOptions options) {
    return call("daft_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * daily.dev Post. Fetch one public daily.dev post by URL, slug, or id. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/dailydev/post}
   */
  public ApiResponse dailydevPost(DailydevPostParams params) {
    return dailydevPost(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/dailydev/post} with per-request options. */
  public ApiResponse dailydevPost(DailydevPostParams params, RequestOptions options) {
    return call("dailydev_post", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * daily.dev Search. Search public daily.dev posts by keyword or by a tag, source, or squad URL. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/dailydev/search}
   */
  public ApiResponse dailydevSearch(DailydevSearchParams params) {
    return dailydevSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/dailydev/search} with per-request options. */
  public ApiResponse dailydevSearch(DailydevSearchParams params, RequestOptions options) {
    return call("dailydev_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Daily Maverick Article. Read one Daily Maverick story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/dailymaverick/article}
   */
  public ApiResponse dailymaverickArticle(DailymaverickArticleParams params) {
    return dailymaverickArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/dailymaverick/article} with per-request options. */
  public ApiResponse dailymaverickArticle(DailymaverickArticleParams params, RequestOptions options) {
    return call("dailymaverick_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Daily Maverick Search. List Daily Maverick stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/dailymaverick/search}
   */
  public ApiResponse dailymaverickSearch(DailymaverickSearchParams params) {
    return dailymaverickSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/dailymaverick/search} with per-request options. */
  public ApiResponse dailymaverickSearch(DailymaverickSearchParams params, RequestOptions options) {
    return call("dailymaverick_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Dark Reading Article. Read one Dark Reading story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/darkreading/article}
   */
  public ApiResponse darkreadingArticle(DarkreadingArticleParams params) {
    return darkreadingArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/darkreading/article} with per-request options. */
  public ApiResponse darkreadingArticle(DarkreadingArticleParams params, RequestOptions options) {
    return call("darkreading_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Dark Reading Search. List Dark Reading stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/darkreading/search}
   */
  public ApiResponse darkreadingSearch(DarkreadingSearchParams params) {
    return darkreadingSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/darkreading/search} with per-request options. */
  public ApiResponse darkreadingSearch(DarkreadingSearchParams params, RequestOptions options) {
    return call("darkreading_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Darty Product. Read one Darty product sheet from a product URL or a Darty product id. You get price, brand, availability, rating, and specifications. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/darty/product}
   */
  public ApiResponse dartyProduct(DartyProductParams params) {
    return dartyProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/darty/product} with per-request options. */
  public ApiResponse dartyProduct(DartyProductParams params, RequestOptions options) {
    return call("darty_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Darty Search. Search Darty by keyword or search URL and page through the listing. Each card has title, price, brand, seller, and product link. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/darty/search}
   */
  public ApiResponse dartySearch(DartySearchParams params) {
    return dartySearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/darty/search} with per-request options. */
  public ApiResponse dartySearch(DartySearchParams params, RequestOptions options) {
    return call("darty_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Dataset Linkedin Company. Query the LinkedIn company dataset with Elasticsearch Query DSL. Filter by name, domain, industry, headcount, and country. POST-only, 100 credits per row returned. Credit cost: 100 credits per row.
   *
   * <p>{@code POST /v2/datasets/linkedin/company}
   */
  public ApiResponse datasetsLinkedinCompany(DatasetsLinkedinCompanyParams params) {
    return datasetsLinkedinCompany(params, RequestOptions.defaults());
  }

  /** {@code POST /v2/datasets/linkedin/company} with per-request options. */
  public ApiResponse datasetsLinkedinCompany(DatasetsLinkedinCompanyParams params, RequestOptions options) {
    return call("datasets_linkedin_company", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * DBA Ad. One DBA classified. query is the full ad URL from a search result. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/dba/ad}
   */
  public ApiResponse dbaAd(DbaAdParams params) {
    return dbaAd(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/dba/ad} with per-request options. */
  public ApiResponse dbaAd(DbaAdParams params, RequestOptions options) {
    return call("dba_ad", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * DBA Search. DBA classifieds search. query is a keyword such as cykel, or a results URL. page starts at 1. DBA Markedspladsen, the general classifieds marketplace. Vehicle sections under /mobility are not searched. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/dba/search}
   */
  public ApiResponse dbaSearch(DbaSearchParams params) {
    return dbaSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/dba/search} with per-request options. */
  public ApiResponse dbaSearch(DbaSearchParams params, RequestOptions options) {
    return call("dba_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Deadline Article. Read one Deadline story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/deadline/article}
   */
  public ApiResponse deadlineArticle(DeadlineArticleParams params) {
    return deadlineArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/deadline/article} with per-request options. */
  public ApiResponse deadlineArticle(DeadlineArticleParams params, RequestOptions options) {
    return call("deadline_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Deadline Search. List Deadline stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/deadline/search}
   */
  public ApiResponse deadlineSearch(DeadlineSearchParams params) {
    return deadlineSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/deadline/search} with per-request options. */
  public ApiResponse deadlineSearch(DeadlineSearchParams params, RequestOptions options) {
    return call("deadline_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * DealSeek Deal. Fetch one DealSeek deal as a flat object, with the current price and the date the offer stays valid when the page publishes it. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/dealseek/deal}
   */
  public ApiResponse dealseekDeal(DealseekDealParams params) {
    return dealseekDeal(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/dealseek/deal} with per-request options. */
  public ApiResponse dealseekDeal(DealseekDealParams params, RequestOptions options) {
    return call("dealseek_deal", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * DealSeek Search. List current DealSeek deals for a keyword or a listing URL, with the price printed on each card. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/dealseek/search}
   */
  public ApiResponse dealseekSearch(DealseekSearchParams params) {
    return dealseekSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/dealseek/search} with per-request options. */
  public ApiResponse dealseekSearch(DealseekSearchParams params, RequestOptions options) {
    return call("dealseek_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Decathlon Product. Read one Decathlon product from a product URL, a product path, or a keyword. A keyword uses the first search hit. Set region when the query does not already name the shop. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/decathlon/product}
   */
  public ApiResponse decathlonProduct(DecathlonProductParams params) {
    return decathlonProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/decathlon/product} with per-request options. */
  public ApiResponse decathlonProduct(DecathlonProductParams params, RequestOptions options) {
    return call("decathlon_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Decathlon Search. Search a Decathlon shop with a keyword or a search URL. Choose the country with region, or let a full link pick the shop, then page through titles, prices, and product links. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/decathlon/search}
   */
  public ApiResponse decathlonSearch(DecathlonSearchParams params) {
    return decathlonSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/decathlon/search} with per-request options. */
  public ApiResponse decathlonSearch(DecathlonSearchParams params, RequestOptions options) {
    return call("decathlon_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Decrypt Article. Read one Decrypt story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/decrypt/article}
   */
  public ApiResponse decryptArticle(DecryptArticleParams params) {
    return decryptArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/decrypt/article} with per-request options. */
  public ApiResponse decryptArticle(DecryptArticleParams params, RequestOptions options) {
    return call("decrypt_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Decrypt Search. List Decrypt stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/decrypt/search}
   */
  public ApiResponse decryptSearch(DecryptSearchParams params) {
    return decryptSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/decrypt/search} with per-request options. */
  public ApiResponse decryptSearch(DecryptSearchParams params, RequestOptions options) {
    return call("decrypt_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Defense News Article. Read one Defense News story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/defensenews/article}
   */
  public ApiResponse defensenewsArticle(DefensenewsArticleParams params) {
    return defensenewsArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/defensenews/article} with per-request options. */
  public ApiResponse defensenewsArticle(DefensenewsArticleParams params, RequestOptions options) {
    return call("defensenews_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Defense News Search. List Defense News stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/defensenews/search}
   */
  public ApiResponse defensenewsSearch(DefensenewsSearchParams params) {
    return defensenewsSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/defensenews/search} with per-request options. */
  public ApiResponse defensenewsSearch(DefensenewsSearchParams params, RequestOptions options) {
    return call("defensenews_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Democracy Now Article. Read one Democracy Now story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/democracynow/article}
   */
  public ApiResponse democracynowArticle(DemocracynowArticleParams params) {
    return democracynowArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/democracynow/article} with per-request options. */
  public ApiResponse democracynowArticle(DemocracynowArticleParams params, RequestOptions options) {
    return call("democracynow_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Democracy Now Search. List Democracy Now stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/democracynow/search}
   */
  public ApiResponse democracynowSearch(DemocracynowSearchParams params) {
    return democracynowSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/democracynow/search} with per-request options. */
  public ApiResponse democracynowSearch(DemocracynowSearchParams params, RequestOptions options) {
    return call("democracynow_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Depop Product. Read a Depop listing: price, condition, and seller. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/depop/product}
   */
  public ApiResponse depopProduct(DepopProductParams params) {
    return depopProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/depop/product} with per-request options. */
  public ApiResponse depopProduct(DepopProductParams params, RequestOptions options) {
    return call("depop_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Depop Search. Search Depop listings. country selects the page location and the card currency. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/depop/search}
   */
  public ApiResponse depopSearch(DepopSearchParams params) {
    return depopSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/depop/search} with per-request options. */
  public ApiResponse depopSearch(DepopSearchParams params, RequestOptions options) {
    return call("depop_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Despegar Hotel Ad. One Despegar hotel from its detail URL. review_score and review_count come from the hotel record. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/despegar/ad}
   */
  public ApiResponse despegarAd(DespegarAdParams params) {
    return despegarAd(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/despegar/ad} with per-request options. */
  public ApiResponse despegarAd(DespegarAdParams params, RequestOptions options) {
    return call("despegar_ad", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Despegar Flight Search. Route fares from Despegar. query is BUE-MAD, Buenos Aires - Madrid, or a flights URL such as https://www.despegar.com.ar/vuelos/bue/mad/. Dates are checked but do not change the route page. A URL in query is fetched as-is. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/despegar/flight/search}
   */
  public ApiResponse despegarFlightSearch(DespegarFlightSearchParams params) {
    return despegarFlightSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/despegar/flight/search} with per-request options. */
  public ApiResponse despegarFlightSearch(DespegarFlightSearchParams params, RequestOptions options) {
    return call("despegar_flight_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Despegar Room Offers. Room offers for one Despegar hotel and one stay. query is the accommodations detail URL, or the numeric hotel id together with check_in, check_out, and adults. status is ok when rooms are returned and no_availability when Despegar marks th… Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/despegar/hotel/rooms}
   */
  public ApiResponse despegarHotelRooms(DespegarHotelRoomsParams params) {
    return despegarHotelRooms(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/despegar/hotel/rooms} with per-request options. */
  public ApiResponse despegarHotelRooms(DespegarHotelRoomsParams params, RequestOptions options) {
    return call("despegar_hotel_rooms", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Despegar Location Search. Resolve a city, airport or hotel name, or a Despegar results URL, to a destination id. A results URL is reduced to the place id in the path, such as CIT_982. A detail URL that only contains a hotel number returns 400. return_page_source is… Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/despegar/location/search}
   */
  public ApiResponse despegarLocationSearch(DespegarLocationSearchParams params) {
    return despegarLocationSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/despegar/location/search} with per-request options. */
  public ApiResponse despegarLocationSearch(DespegarLocationSearchParams params, RequestOptions options) {
    return call("despegar_location_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Despegar Hotel Search. Search Despegar hotels by city name or by an accommodations URL. Dates are optional. If both are omitted, the stay is 3 nights starting 21 days from today. One date without the other, or a past date, returns 400. One call is one page of up… Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/despegar/search}
   */
  public ApiResponse despegarSearch(DespegarSearchParams params) {
    return despegarSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/despegar/search} with per-request options. */
  public ApiResponse despegarSearch(DespegarSearchParams params, RequestOptions options) {
    return call("despegar_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Devhunt Product. Fetch one DevHunt tool from its URL or slug. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/devhunt/product}
   */
  public ApiResponse devhuntProduct(DevhuntProductParams params) {
    return devhuntProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/devhunt/product} with per-request options. */
  public ApiResponse devhuntProduct(DevhuntProductParams params, RequestOptions options) {
    return call("devhunt_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Devhunt Search. List DevHunt tools from the homepage, a category URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/devhunt/search}
   */
  public ApiResponse devhuntSearch(DevhuntSearchParams params) {
    return devhuntSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/devhunt/search} with per-request options. */
  public ApiResponse devhuntSearch(DevhuntSearchParams params, RequestOptions options) {
    return call("devhunt_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * DigiKey Product. Get a DigiKey product page: part numbers, manufacturer, price tiers, stock, images, datasheet and specs via browser rendering. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/digikey/product}
   */
  public ApiResponse digikeyProduct(DigikeyProductParams params) {
    return digikeyProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/digikey/product} with per-request options. */
  public ApiResponse digikeyProduct(DigikeyProductParams params, RequestOptions options) {
    return call("digikey_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * DigiKey Search. Search DigiKey country sites by keyword or result/filter URL. Returns category branches or product listings with pagination via browser rendering. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/digikey/search}
   */
  public ApiResponse digikeySearch(DigikeySearchParams params) {
    return digikeySearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/digikey/search} with per-request options. */
  public ApiResponse digikeySearch(DigikeySearchParams params, RequestOptions options) {
    return call("digikey_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Dior Product. Read a Dior product page. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/dior/product}
   */
  public ApiResponse diorProduct(DiorProductParams params) {
    return diorProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/dior/product} with per-request options. */
  public ApiResponse diorProduct(DiorProductParams params, RequestOptions options) {
    return call("dior_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * DOAJ Article. Fetch one DOAJ article by its id or by a doaj.org article URL. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/doaj/article}
   */
  public ApiResponse doajArticle(DoajArticleParams params) {
    return doajArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/doaj/article} with per-request options. */
  public ApiResponse doajArticle(DoajArticleParams params, RequestOptions options) {
    return call("doaj_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * DOAJ Journal. Fetch one DOAJ journal by ISSN, journal id, or a doaj.org toc URL. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/doaj/journal}
   */
  public ApiResponse doajJournal(DoajJournalParams params) {
    return doajJournal(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/doaj/journal} with per-request options. */
  public ApiResponse doajJournal(DoajJournalParams params, RequestOptions options) {
    return call("doaj_journal", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * DOAJ Search. Search DOAJ articles or journals. kind is article (default) or journal. Article ids and journal ISSNs are the detail keys. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/doaj/search}
   */
  public ApiResponse doajSearch(DoajSearchParams params) {
    return doajSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/doaj/search} with per-request options. */
  public ApiResponse doajSearch(DoajSearchParams params, RequestOptions options) {
    return call("doaj_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Domain DNSBL. Check if a domain or IP address is listed in DNS-based blacklists (DNSBL), with detailed provider-level detection and category information. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/domain/dnsbl}
   */
  public ApiResponse domainDnsbl(DomainDnsblParams params) {
    return domainDnsbl(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/domain/dnsbl} with per-request options. */
  public ApiResponse domainDnsbl(DomainDnsblParams params, RequestOptions options) {
    return call("domain_dnsbl", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Domain Malicious. Check if a domain or IP address has been flagged as malicious across multiple threat intelligence feeds, with source attribution. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/domain/malicious}
   */
  public ApiResponse domainMalicious(DomainMaliciousParams params) {
    return domainMalicious(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/domain/malicious} with per-request options. */
  public ApiResponse domainMalicious(DomainMaliciousParams params, RequestOptions options) {
    return call("domain_malicious", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Domain Whois. Retrieve WHOIS registration data for any domain, including registration dates, registrar details, name servers, and contact information. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/domain/whois}
   */
  public ApiResponse domainWhois(DomainWhoisParams params) {
    return domainWhois(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/domain/whois} with per-request options. */
  public ApiResponse domainWhois(DomainWhoisParams params, RequestOptions options) {
    return call("domain_whois", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Domain.com.au Property. Read one Domain.com.au listing from its URL. The response is a flat object with price, address, agency, and photos. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/domaincomau/property}
   */
  public ApiResponse domaincomauProperty(DomaincomauPropertyParams params) {
    return domaincomauProperty(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/domaincomau/property} with per-request options. */
  public ApiResponse domaincomauProperty(DomaincomauPropertyParams params, RequestOptions options) {
    return call("domaincomau_property", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Domain.com.au Search. Search Domain.com.au by suburb. mode is sale, rent, or sold. page starts at 1. Each card has a dollar price and a price label rebuilt from that amount. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/domaincomau/search}
   */
  public ApiResponse domaincomauSearch(DomaincomauSearchParams params) {
    return domaincomauSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/domaincomau/search} with per-request options. */
  public ApiResponse domaincomauSearch(DomaincomauSearchParams params, RequestOptions options) {
    return call("domaincomau_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * DoneDeal Ad. Read one DoneDeal ad, including its price, location, date, description, images, and seller. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/donedeal/ad}
   */
  public ApiResponse donedealAd(DonedealAdParams params) {
    return donedealAd(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/donedeal/ad} with per-request options. */
  public ApiResponse donedealAd(DonedealAdParams params, RequestOptions options) {
    return call("donedeal_ad", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * DoneDeal Search. List DoneDeal classifieds for a keyword or a search URL, with price, location, and the date the page publishes. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/donedeal/search}
   */
  public ApiResponse donedealSearch(DonedealSearchParams params) {
    return donedealSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/donedeal/search} with per-request options. */
  public ApiResponse donedealSearch(DonedealSearchParams params, RequestOptions options) {
    return call("donedeal_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * DuckDuckGo Search. Query DuckDuckGo via API and retrieve structured organic results with region and language. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/duckduckgo/search}
   */
  public ApiResponse duckduckgoSearch(DuckduckgoSearchParams params) {
    return duckduckgoSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/duckduckgo/search} with per-request options. */
  public ApiResponse duckduckgoSearch(DuckduckgoSearchParams params, RequestOptions options) {
    return call("duckduckgo_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Yale Environment 360 Article. Read one Yale Environment 360 story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/e360/article}
   */
  public ApiResponse e360Article(E360ArticleParams params) {
    return e360Article(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/e360/article} with per-request options. */
  public ApiResponse e360Article(E360ArticleParams params, RequestOptions options) {
    return call("e360_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Yale Environment 360 Search. List Yale Environment 360 stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/e360/search}
   */
  public ApiResponse e360Search(E360SearchParams params) {
    return e360Search(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/e360/search} with per-request options. */
  public ApiResponse e360Search(E360SearchParams params, RequestOptions options) {
    return call("e360_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * eBay Product. eBay Product API: one listing on a supported eBay site, by URL or item id (300 credits). Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/ebay/product}
   */
  public ApiResponse ebayProduct(EbayProductParams params) {
    return ebayProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/ebay/product} with per-request options. */
  public ApiResponse ebayProduct(EbayProductParams params, RequestOptions options) {
    return call("ebay_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * eBay Search. eBay Search API: search listings on supported eBay sites. Returns price, seller, and pagination (300 credits). Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/ebay/search}
   */
  public ApiResponse ebaySearch(EbaySearchParams params) {
    return ebaySearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/ebay/search} with per-request options. */
  public ApiResponse ebaySearch(EbaySearchParams params, RequestOptions options) {
    return call("ebay_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * El Corte Inglés Product. El Corte Inglés Product API. Fetch a full product page from elcorteingles.es by URL or product id. Returns pricing, stock, images and identifiers via browser rendering. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/elcorteingles/product}
   */
  public ApiResponse elcorteinglesProduct(ElcorteinglesProductParams params) {
    return elcorteinglesProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/elcorteingles/product} with per-request options. */
  public ApiResponse elcorteinglesProduct(ElcorteinglesProductParams params, RequestOptions options) {
    return call("elcorteingles_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * El Corte Inglés Search. El Corte Inglés Search API. Search product listings on elcorteingles.es by keyword or URL. Returns prices, brands, images and pagination via webunlocker. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/elcorteingles/search}
   */
  public ApiResponse elcorteinglesSearch(ElcorteinglesSearchParams params) {
    return elcorteinglesSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/elcorteingles/search} with per-request options. */
  public ApiResponse elcorteinglesSearch(ElcorteinglesSearchParams params, RequestOptions options) {
    return call("elcorteingles_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * E.Leclerc Product. Read one E.Leclerc product by EAN or product URL. Pass store_id for that store's drive and click-and-collect price. A store with no row for that EAN returns 404. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/eleclerc/product}
   */
  public ApiResponse eleclercProduct(EleclercProductParams params) {
    return eleclercProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/eleclerc/product} with per-request options. */
  public ApiResponse eleclercProduct(EleclercProductParams params, RequestOptions options) {
    return call("eleclerc_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * E.Leclerc Search. Search E.Leclerc products by keyword, with pagination. store_id biases the list, and national offers stay mixed in. Compare one EAN across stores with the product endpoint. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/eleclerc/search}
   */
  public ApiResponse eleclercSearch(EleclercSearchParams params) {
    return eleclercSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/eleclerc/search} with per-request options. */
  public ApiResponse eleclercSearch(EleclercSearchParams params, RequestOptions options) {
    return call("eleclerc_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * E.Leclerc Suggest. Get instant product autocomplete suggestions from E.Leclerc for a given keyword or EAN. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/eleclerc/suggest}
   */
  public ApiResponse eleclercSuggest(EleclercSuggestParams params) {
    return eleclercSuggest(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/eleclerc/suggest} with per-request options. */
  public ApiResponse eleclercSuggest(EleclercSuggestParams params, RequestOptions options) {
    return call("eleclerc_suggest", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Electrek Article. Read one Electrek story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/electrek/article}
   */
  public ApiResponse electrekArticle(ElectrekArticleParams params) {
    return electrekArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/electrek/article} with per-request options. */
  public ApiResponse electrekArticle(ElectrekArticleParams params, RequestOptions options) {
    return call("electrek_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Electrek Search. List Electrek stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/electrek/search}
   */
  public ApiResponse electrekSearch(ElectrekSearchParams params) {
    return electrekSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/electrek/search} with per-request options. */
  public ApiResponse electrekSearch(ElectrekSearchParams params, RequestOptions options) {
    return call("electrek_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Elkjop Product. Product detail from Elgiganten Denmark, Elgiganten Sweden, or Elkjøp Norway. query is the full product URL. The price stays in DKK, SEK, or NOK. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/elkjop/product}
   */
  public ApiResponse elkjopProduct(ElkjopProductParams params) {
    return elkjopProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/elkjop/product} with per-request options. */
  public ApiResponse elkjopProduct(ElkjopProductParams params, RequestOptions options) {
    return call("elkjop_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Elkjop Search. Search Elgiganten Denmark, Elgiganten Sweden, or Elkjøp Norway. query is a product keyword such as hovedtelefoner, or a full search URL. region is dk, se, or no and defaults to dk. page starts at 1. Prices stay in DKK, SEK, or NOK. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/elkjop/search}
   */
  public ApiResponse elkjopSearch(ElkjopSearchParams params) {
    return elkjopSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/elkjop/search} with per-request options. */
  public ApiResponse elkjopSearch(ElkjopSearchParams params, RequestOptions options) {
    return call("elkjop_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Elko Product. One product on elko.is. query is the full product URL. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/elko/product}
   */
  public ApiResponse elkoProduct(ElkoProductParams params) {
    return elkoProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/elko/product} with per-request options. */
  public ApiResponse elkoProduct(ElkoProductParams params, RequestOptions options) {
    return call("elko_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Elko Search. Product search on elko.is. query is keywords such as iphone, or a full search URL. page starts at 1. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/elko/search}
   */
  public ApiResponse elkoSearch(ElkoSearchParams params) {
    return elkoSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/elko/search} with per-request options. */
  public ApiResponse elkoSearch(ElkoSearchParams params, RequestOptions options) {
    return call("elko_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * El Mundo Article. Read one El Mundo story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/elmundo/article}
   */
  public ApiResponse elmundoArticle(ElmundoArticleParams params) {
    return elmundoArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/elmundo/article} with per-request options. */
  public ApiResponse elmundoArticle(ElmundoArticleParams params, RequestOptions options) {
    return call("elmundo_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * El Mundo Search. List El Mundo stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/elmundo/search}
   */
  public ApiResponse elmundoSearch(ElmundoSearchParams params) {
    return elmundoSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/elmundo/search} with per-request options. */
  public ApiResponse elmundoSearch(ElmundoSearchParams params, RequestOptions options) {
    return call("elmundo_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * El País Article. Read one El País story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/elpais/article}
   */
  public ApiResponse elpaisArticle(ElpaisArticleParams params) {
    return elpaisArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/elpais/article} with per-request options. */
  public ApiResponse elpaisArticle(ElpaisArticleParams params, RequestOptions options) {
    return call("elpais_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * El País Search. List El País stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/elpais/search}
   */
  public ApiResponse elpaisSearch(ElpaisSearchParams params) {
    return elpaisSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/elpais/search} with per-request options. */
  public ApiResponse elpaisSearch(ElpaisSearchParams params, RequestOptions options) {
    return call("elpais_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Email Analyzes. Analyze a domain to retrieve its email infrastructure. Microsoft 365 and Google Workspace domains, SPF records, and DNS configurations. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/email/analyzes}
   */
  public ApiResponse emailAnalyzes(EmailAnalyzesParams params) {
    return emailAnalyzes(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/email/analyzes} with per-request options. */
  public ApiResponse emailAnalyzes(EmailAnalyzesParams params, RequestOptions options) {
    return call("email_analyzes", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Email Finder. Find verified professional email addresses by combining a person's full name with their company domain or company name. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/email/finder}
   */
  public ApiResponse emailFinder(EmailFinderParams params) {
    return emailFinder(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/email/finder} with per-request options. */
  public ApiResponse emailFinder(EmailFinderParams params, RequestOptions options) {
    return call("email_finder", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Email Verify. Verify whether an email address is valid and deliverable, returning a clear status to prevent bounces and maintain list hygiene. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/email/verify}
   */
  public ApiResponse emailVerify(EmailVerifyParams params) {
    return emailVerify(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/email/verify} with per-request options. */
  public ApiResponse emailVerify(EmailVerifyParams params, RequestOptions options) {
    return call("email_verify", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * END. Clothing Product. Read an END. Clothing product, including the selling price shown on the page. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/endclothing/product}
   */
  public ApiResponse endclothingProduct(EndclothingProductParams params) {
    return endclothingProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/endclothing/product} with per-request options. */
  public ApiResponse endclothingProduct(EndclothingProductParams params, RequestOptions options) {
    return call("endclothing_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * END. Clothing Search. Search END. Clothing and return product cards with the shelf price. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/endclothing/search}
   */
  public ApiResponse endclothingSearch(EndclothingSearchParams params) {
    return endclothingSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/endclothing/search} with per-request options. */
  public ApiResponse endclothingSearch(EndclothingSearchParams params, RequestOptions options) {
    return call("endclothing_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Endpoints News Article. Read one Endpoints News story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/endpoints/article}
   */
  public ApiResponse endpointsArticle(EndpointsArticleParams params) {
    return endpointsArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/endpoints/article} with per-request options. */
  public ApiResponse endpointsArticle(EndpointsArticleParams params, RequestOptions options) {
    return call("endpoints_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Endpoints News Search. List Endpoints News stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/endpoints/search}
   */
  public ApiResponse endpointsSearch(EndpointsSearchParams params) {
    return endpointsSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/endpoints/search} with per-request options. */
  public ApiResponse endpointsSearch(EndpointsSearchParams params, RequestOptions options) {
    return call("endpoints_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Epic Games Product. Get an Epic Games Store game from its URL or slug, including the price shown on the page. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/epicgames/product}
   */
  public ApiResponse epicgamesProduct(EpicgamesProductParams params) {
    return epicgamesProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/epicgames/product} with per-request options. */
  public ApiResponse epicgamesProduct(EpicgamesProductParams params, RequestOptions options) {
    return call("epicgames_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Epic Games Search. Search the Epic Games Store by keyword and return game cards with the price shown on the page. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/epicgames/search}
   */
  public ApiResponse epicgamesSearch(EpicgamesSearchParams params) {
    return epicgamesSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/epicgames/search} with per-request options. */
  public ApiResponse epicgamesSearch(EpicgamesSearchParams params, RequestOptions options) {
    return call("epicgames_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Etsy Listing. Retrieve one Etsy listing by URL or listing id. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/etsy/listing}
   */
  public ApiResponse etsyListing(EtsyListingParams params) {
    return etsyListing(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/etsy/listing} with per-request options. */
  public ApiResponse etsyListing(EtsyListingParams params, RequestOptions options) {
    return call("etsy_listing", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Etsy Search. Search Etsy listings by keyword, search URL, or shop URL. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/etsy/search}
   */
  public ApiResponse etsySearch(EtsySearchParams params) {
    return etsySearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/etsy/search} with per-request options. */
  public ApiResponse etsySearch(EtsySearchParams params, RequestOptions options) {
    return call("etsy_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Eurogamer Article. Read one Eurogamer story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/eurogamer/article}
   */
  public ApiResponse eurogamerArticle(EurogamerArticleParams params) {
    return eurogamerArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/eurogamer/article} with per-request options. */
  public ApiResponse eurogamerArticle(EurogamerArticleParams params, RequestOptions options) {
    return call("eurogamer_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Eurogamer Search. List Eurogamer stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/eurogamer/search}
   */
  public ApiResponse eurogamerSearch(EurogamerSearchParams params) {
    return eurogamerSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/eurogamer/search} with per-request options. */
  public ApiResponse eurogamerSearch(EurogamerSearchParams params, RequestOptions options) {
    return call("eurogamer_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Euronews Article. Read one Euronews story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/euronews/article}
   */
  public ApiResponse euronewsArticle(EuronewsArticleParams params) {
    return euronewsArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/euronews/article} with per-request options. */
  public ApiResponse euronewsArticle(EuronewsArticleParams params, RequestOptions options) {
    return call("euronews_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Euronews Search. List Euronews stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/euronews/search}
   */
  public ApiResponse euronewsSearch(EuronewsSearchParams params) {
    return euronewsSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/euronews/search} with per-request options. */
  public ApiResponse euronewsSearch(EuronewsSearchParams params, RequestOptions options) {
    return call("euronews_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Europages Company. Europages company profile with address, supplier type and the products listed on the page (100 credits). Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/europages/company}
   */
  public ApiResponse europagesCompany(EuropagesCompanyParams params) {
    return europagesCompany(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/europages/company} with per-request options. */
  public ApiResponse europagesCompany(EuropagesCompanyParams params, RequestOptions options) {
    return call("europages_company", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Europages Search. Search Europages suppliers by keyword or category URL. Returns company cards and pagination (100 credits). Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/europages/search}
   */
  public ApiResponse europagesSearch(EuropagesSearchParams params) {
    return europagesSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/europages/search} with per-request options. */
  public ApiResponse europagesSearch(EuropagesSearchParams params, RequestOptions options) {
    return call("europages_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Eventbrite Event. Get one Eventbrite event by detail URL or numeric id: venue, organizer, schedule, and description (100 credits). Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/eventbrite/event}
   */
  public ApiResponse eventbriteEvent(EventbriteEventParams params) {
    return eventbriteEvent(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/eventbrite/event} with per-request options. */
  public ApiResponse eventbriteEvent(EventbriteEventParams params, RequestOptions options) {
    return call("eventbrite_event", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Eventbrite Search. Search Eventbrite events by keyword or paste a city/category URL. Returns event cards and pagination (100 credits). Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/eventbrite/search}
   */
  public ApiResponse eventbriteSearch(EventbriteSearchParams params) {
    return eventbriteSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/eventbrite/search} with per-request options. */
  public ApiResponse eventbriteSearch(EventbriteSearchParams params, RequestOptions options) {
    return call("eventbrite_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Expedia Ad. Fetch one Expedia hotel from its information URL: name, postal address, and amenity groups. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/expedia/ad}
   */
  public ApiResponse expediaAd(ExpediaAdParams params) {
    return expediaAd(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/expedia/ad} with per-request options. */
  public ApiResponse expediaAd(ExpediaAdParams params, RequestOptions options) {
    return call("expedia_ad", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Expedia Flight. Search Expedia flights by airport route and dates, or by a flight search URL. Each offer includes the airline, times, stops, and displayed price. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/expedia/flight}
   */
  public ApiResponse expediaFlight(ExpediaFlightParams params) {
    return expediaFlight(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/expedia/flight} with per-request options. */
  public ApiResponse expediaFlight(ExpediaFlightParams params, RequestOptions options) {
    return call("expedia_flight", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Expedia Search. Execute a hotel search on Expedia using a direct search URL and receive structured hotel listings with prices, ratings, and availability. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/expedia/search}
   */
  public ApiResponse expediaSearch(ExpediaSearchParams params) {
    return expediaSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/expedia/search} with per-request options. */
  public ApiResponse expediaSearch(ExpediaSearchParams params, RequestOptions options) {
    return call("expedia_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Fashionphile Product. Load one Fashionphile product from a handle or a product URL. Keywords and search URLs belong on the search endpoint. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/fashionphile/product}
   */
  public ApiResponse fashionphileProduct(FashionphileProductParams params) {
    return fashionphileProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/fashionphile/product} with per-request options. */
  public ApiResponse fashionphileProduct(FashionphileProductParams params, RequestOptions options) {
    return call("fashionphile_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Fashionphile Search. Search Fashionphile by keywords, a search URL, a collection URL, or a products.json URL. A product handle or product URL belongs on the product endpoint. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/fashionphile/search}
   */
  public ApiResponse fashionphileSearch(FashionphileSearchParams params) {
    return fashionphileSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/fashionphile/search} with per-request options. */
  public ApiResponse fashionphileSearch(FashionphileSearchParams params, RequestOptions options) {
    return call("fashionphile_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Fast Company Article. Read one Fast Company story: headline, byline, timestamps, and paragraphs. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/fastcompany/article}
   */
  public ApiResponse fastcompanyArticle(FastcompanyArticleParams params) {
    return fastcompanyArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/fastcompany/article} with per-request options. */
  public ApiResponse fastcompanyArticle(FastcompanyArticleParams params, RequestOptions options) {
    return call("fastcompany_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Fast Company Search. List Fast Company stories from the front page or a keyword. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/fastcompany/search}
   */
  public ApiResponse fastcompanySearch(FastcompanySearchParams params) {
    return fastcompanySearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/fastcompany/search} with per-request options. */
  public ApiResponse fastcompanySearch(FastcompanySearchParams params, RequestOptions options) {
    return call("fastcompany_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Frankfurter Allgemeine Article. Read one Frankfurter Allgemeine story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/faz/article}
   */
  public ApiResponse fazArticle(FazArticleParams params) {
    return fazArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/faz/article} with per-request options. */
  public ApiResponse fazArticle(FazArticleParams params, RequestOptions options) {
    return call("faz_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Frankfurter Allgemeine Search. List Frankfurter Allgemeine stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/faz/search}
   */
  public ApiResponse fazSearch(FazSearchParams params) {
    return fazSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/faz/search} with per-request options. */
  public ApiResponse fazSearch(FazSearchParams params, RequestOptions options) {
    return call("faz_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Fazier Product. Get one Fazier launch, including its pitch, makers, and product URL. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/fazier/product}
   */
  public ApiResponse fazierProduct(FazierProductParams params) {
    return fazierProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/fazier/product} with per-request options. */
  public ApiResponse fazierProduct(FazierProductParams params, RequestOptions options) {
    return call("fazier_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Fazier Search. List Fazier product launches for a day, a week, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/fazier/search}
   */
  public ApiResponse fazierSearch(FazierSearchParams params) {
    return fazierSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/fazier/search} with per-request options. */
  public ApiResponse fazierSearch(FazierSearchParams params, RequestOptions options) {
    return call("fazier_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Send feedback. Tell the Piloterr team about a problem or a need you met with this API: an error, wrong or missing data, docs that do not match the API, friction, or a missing feature. Credit cost: 0 credits per call (free of charge), and it does not count against your key's quotas. The team reads every report. Give endpoint and request_id when you have them, and leave secrets out. Sending the same report again adds an occurrence.
   *
   * <p>{@code POST /v2/feedback}
   */
  public ApiResponse feedback(FeedbackParams params) {
    return feedback(params, RequestOptions.defaults());
  }

  /** {@code POST /v2/feedback} with per-request options. */
  public ApiResponse feedback(FeedbackParams params, RequestOptions options) {
    return call("feedback", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Fierce Pharma Article. Read one Fierce Pharma story: headline, byline, timestamps, and paragraphs. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/fiercepharma/article}
   */
  public ApiResponse fiercepharmaArticle(FiercepharmaArticleParams params) {
    return fiercepharmaArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/fiercepharma/article} with per-request options. */
  public ApiResponse fiercepharmaArticle(FiercepharmaArticleParams params, RequestOptions options) {
    return call("fiercepharma_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Fierce Pharma Search. List Fierce Pharma stories from the front page or a keyword. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/fiercepharma/search}
   */
  public ApiResponse fiercepharmaSearch(FiercepharmaSearchParams params) {
    return fiercepharmaSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/fiercepharma/search} with per-request options. */
  public ApiResponse fiercepharmaSearch(FiercepharmaSearchParams params, RequestOptions options) {
    return call("fiercepharma_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Chewy Products Finder. Find Chewy product URLs by product name, ID, or any combination of filters to use in product detail and rendering API calls. Credit cost: 0 credits per call (free of charge).
   *
   * <p>{@code GET /v2/finder/chewy-products}
   */
  public ApiResponse finderChewyProducts(FinderChewyProductsParams params) {
    return finderChewyProducts(params, RequestOptions.defaults());
  }

  /** {@code GET /v2/finder/chewy-products} with per-request options. */
  public ApiResponse finderChewyProducts(FinderChewyProductsParams params, RequestOptions options) {
    return call("finder_chewy_products", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Eleclerc Stores Finder. Search Eleclerc stores by name or city to retrieve contact details, opening hours, and geolocation. Credit cost: 0 credits per call (free of charge).
   *
   * <p>{@code GET /v2/finder/eleclerc-stores}
   */
  public ApiResponse finderEleclercStores(FinderEleclercStoresParams params) {
    return finderEleclercStores(params, RequestOptions.defaults());
  }

  /** {@code GET /v2/finder/eleclerc-stores} with per-request options. */
  public ApiResponse finderEleclercStores(FinderEleclercStoresParams params, RequestOptions options) {
    return call("finder_eleclerc_stores", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Google Countries Finder. Search the list of Google-supported countries by name or country code to use in Google Search API requests. Credit cost: 0 credits per call (free of charge).
   *
   * <p>{@code GET /v2/finder/google-countries}
   */
  public ApiResponse finderGoogleCountries(FinderGoogleCountriesParams params) {
    return finderGoogleCountries(params, RequestOptions.defaults());
  }

  /** {@code GET /v2/finder/google-countries} with per-request options. */
  public ApiResponse finderGoogleCountries(FinderGoogleCountriesParams params, RequestOptions options) {
    return call("finder_google_countries", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Google Languages Finder. Search the list of Google-supported languages by name to retrieve language codes for use in Google Search API requests. Credit cost: 0 credits per call (free of charge).
   *
   * <p>{@code GET /v2/finder/google-languages}
   */
  public ApiResponse finderGoogleLanguages(FinderGoogleLanguagesParams params) {
    return finderGoogleLanguages(params, RequestOptions.defaults());
  }

  /** {@code GET /v2/finder/google-languages} with per-request options. */
  public ApiResponse finderGoogleLanguages(FinderGoogleLanguagesParams params, RequestOptions options) {
    return call("finder_google_languages", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Google Locations Finder. Search Google-supported locations by name to retrieve location IDs and GPS coordinates for geo-targeted search API calls. Credit cost: 0 credits per call (free of charge).
   *
   * <p>{@code GET /v2/finder/google-locations}
   */
  public ApiResponse finderGoogleLocations(FinderGoogleLocationsParams params) {
    return finderGoogleLocations(params, RequestOptions.defaults());
  }

  /** {@code GET /v2/finder/google-locations} with per-request options. */
  public ApiResponse finderGoogleLocations(FinderGoogleLocationsParams params, RequestOptions options) {
    return call("finder_google_locations", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Leroy Merlin Products Finder. Find Leroy Merlin product URLs by product name, ID, or any combination of filters to use in product detail and rendering API calls. Credit cost: 0 credits per call (free of charge).
   *
   * <p>{@code GET /v2/finder/leroymerlin-products}
   */
  public ApiResponse finderLeroymerlinProducts(FinderLeroymerlinProductsParams params) {
    return finderLeroymerlinProducts(params, RequestOptions.defaults());
  }

  /** {@code GET /v2/finder/leroymerlin-products} with per-request options. */
  public ApiResponse finderLeroymerlinProducts(FinderLeroymerlinProductsParams params, RequestOptions options) {
    return call("finder_leroymerlin_products", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Leroy Merlin Stores Finder. Search Leroy Merlin stores by name, city or postal code to retrieve their store ID, slug, address and store locator URL. Credit cost: 0 credits per call (free of charge).
   *
   * <p>{@code GET /v2/finder/leroymerlin-stores}
   */
  public ApiResponse finderLeroymerlinStores(FinderLeroymerlinStoresParams params) {
    return finderLeroymerlinStores(params, RequestOptions.defaults());
  }

  /** {@code GET /v2/finder/leroymerlin-stores} with per-request options. */
  public ApiResponse finderLeroymerlinStores(FinderLeroymerlinStoresParams params, RequestOptions options) {
    return call("finder_leroymerlin_stores", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * LinkedIn Industries Finder. Search LinkedIn industry taxonomy to retrieve industry IDs and hierarchies for use in LinkedIn API calls and data enrichment. Credit cost: 0 credits per call (free of charge).
   *
   * <p>{@code GET /v2/finder/linkedin-industries}
   */
  public ApiResponse finderLinkedinIndustries(FinderLinkedinIndustriesParams params) {
    return finderLinkedinIndustries(params, RequestOptions.defaults());
  }

  /** {@code GET /v2/finder/linkedin-industries} with per-request options. */
  public ApiResponse finderLinkedinIndustries(FinderLinkedinIndustriesParams params, RequestOptions options) {
    return call("finder_linkedin_industries", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Mr.Bricolage Stores Finder. Search Mr.Bricolage stores by name, city or postal code to retrieve their store ID, slug, contact information and geolocation. Credit cost: 0 credits per call (free of charge).
   *
   * <p>{@code GET /v2/finder/mrbricolage-stores}
   */
  public ApiResponse finderMrbricolageStores(FinderMrbricolageStoresParams params) {
    return finderMrbricolageStores(params, RequestOptions.defaults());
  }

  /** {@code GET /v2/finder/mrbricolage-stores} with per-request options. */
  public ApiResponse finderMrbricolageStores(FinderMrbricolageStoresParams params, RequestOptions options) {
    return call("finder_mrbricolage_stores", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * FINN Torget Ad. One FINN Torget classified. query is the full ad URL from a search result. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/finn/ad}
   */
  public ApiResponse finnAd(FinnAdParams params) {
    return finnAd(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/finn/ad} with per-request options. */
  public ApiResponse finnAd(FinnAdParams params, RequestOptions options) {
    return call("finn_ad", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * FINN Torget Search. FINN Torget classifieds search. query is a keyword such as sykkel, or a results URL. page starts at 1. FINN Torget only, the marketplace of private ads at /recommerce/forsale. FINN Bil, jobs, and real estate are not searched. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/finn/search}
   */
  public ApiResponse finnSearch(FinnSearchParams params) {
    return finnSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/finn/search} with per-request options. */
  public ApiResponse finnSearch(FinnSearchParams params, RequestOptions options) {
    return call("finn_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Fiverr Profile Info. Extract complete public profile data from any Fiverr seller, including gigs, ratings, reviews, skills, portfolio, and consultation pricing. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/fiverr/profile/info}
   */
  public ApiResponse fiverrProfileInfo(FiverrProfileInfoParams params) {
    return fiverrProfileInfo(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/fiverr/profile/info} with per-request options. */
  public ApiResponse fiverrProfileInfo(FiverrProfileInfoParams params, RequestOptions options) {
    return call("fiverr_profile_info", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Fiverr Search. Search Fiverr gigs using a direct search URL and receive paginated listings with seller information, gig titles, images, and seller levels. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/fiverr/search}
   */
  public ApiResponse fiverrSearch(FiverrSearchParams params) {
    return fiverrSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/fiverr/search} with per-request options. */
  public ApiResponse fiverrSearch(FiverrSearchParams params, RequestOptions options) {
    return call("fiverr_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Flipkart Product. Read one Flipkart product page, including price, highlights, and reviews. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/flipkart/product}
   */
  public ApiResponse flipkartProduct(FlipkartProductParams params) {
    return flipkartProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/flipkart/product} with per-request options. */
  public ApiResponse flipkartProduct(FlipkartProductParams params, RequestOptions options) {
    return call("flipkart_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Flipkart Search. List Flipkart products from a keyword or a search URL. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/flipkart/search}
   */
  public ApiResponse flipkartSearch(FlipkartSearchParams params) {
    return flipkartSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/flipkart/search} with per-request options. */
  public ApiResponse flipkartSearch(FlipkartSearchParams params, RequestOptions options) {
    return call("flipkart_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Fnac Product. Read one Fnac product from its URL or product id. You get the price, brand, EAN, seller, and rating. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/fnac/product}
   */
  public ApiResponse fnacProduct(FnacProductParams params) {
    return fnacProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/fnac/product} with per-request options. */
  public ApiResponse fnacProduct(FnacProductParams params, RequestOptions options) {
    return call("fnac_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Fnac Search. Search Fnac for a keyword or a SearchResult URL. Each card has the product id, name, price, seller, and stock. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/fnac/search}
   */
  public ApiResponse fnacSearch(FnacSearchParams params) {
    return fnacSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/fnac/search} with per-request options. */
  public ApiResponse fnacSearch(FnacSearchParams params, RequestOptions options) {
    return call("fnac_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Folha de S.Paulo Article. Read one Folha de S.Paulo story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/folha/article}
   */
  public ApiResponse folhaArticle(FolhaArticleParams params) {
    return folhaArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/folha/article} with per-request options. */
  public ApiResponse folhaArticle(FolhaArticleParams params, RequestOptions options) {
    return call("folha_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Folha de S.Paulo Search. List Folha de S.Paulo stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/folha/search}
   */
  public ApiResponse folhaSearch(FolhaSearchParams params) {
    return folhaSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/folha/search} with per-request options. */
  public ApiResponse folhaSearch(FolhaSearchParams params, RequestOptions options) {
    return call("folha_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Forbes Article. Read one Forbes story: headline, byline, timestamps, and paragraphs. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/forbes/article}
   */
  public ApiResponse forbesArticle(ForbesArticleParams params) {
    return forbesArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/forbes/article} with per-request options. */
  public ApiResponse forbesArticle(ForbesArticleParams params, RequestOptions options) {
    return call("forbes_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Forbes Search. List Forbes stories from the front page or a keyword. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/forbes/search}
   */
  public ApiResponse forbesSearch(ForbesSearchParams params) {
    return forbesSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/forbes/search} with per-request options. */
  public ApiResponse forbesSearch(ForbesSearchParams params, RequestOptions options) {
    return call("forbes_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Foreign Policy Article. Read one Foreign Policy story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/foreignpolicy/article}
   */
  public ApiResponse foreignpolicyArticle(ForeignpolicyArticleParams params) {
    return foreignpolicyArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/foreignpolicy/article} with per-request options. */
  public ApiResponse foreignpolicyArticle(ForeignpolicyArticleParams params, RequestOptions options) {
    return call("foreignpolicy_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Foreign Policy Search. List Foreign Policy stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/foreignpolicy/search}
   */
  public ApiResponse foreignpolicySearch(ForeignpolicySearchParams params) {
    return foreignpolicySearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/foreignpolicy/search} with per-request options. */
  public ApiResponse foreignpolicySearch(ForeignpolicySearchParams params, RequestOptions options) {
    return call("foreignpolicy_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Forever 21 Product. Read a Forever 21 product by handle or URL. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/forever21/product}
   */
  public ApiResponse forever21Product(Forever21ProductParams params) {
    return forever21Product(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/forever21/product} with per-request options. */
  public ApiResponse forever21Product(Forever21ProductParams params, RequestOptions options) {
    return call("forever21_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Fortune Article. Read one Fortune story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/fortune/article}
   */
  public ApiResponse fortuneArticle(FortuneArticleParams params) {
    return fortuneArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/fortune/article} with per-request options. */
  public ApiResponse fortuneArticle(FortuneArticleParams params, RequestOptions options) {
    return call("fortune_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Fortune Search. List Fortune stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/fortune/search}
   */
  public ApiResponse fortuneSearch(FortuneSearchParams params) {
    return fortuneSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/fortune/search} with per-request options. */
  public ApiResponse fortuneSearch(FortuneSearchParams params, RequestOptions options) {
    return call("fortune_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Fotocasa Property Ad. Get a full Fotocasa listing by URL: price, features, coordinates, energy certificate, images, and agency (browser rendering, 200 credits). Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/fotocasa/ad}
   */
  public ApiResponse fotocasaAd(FotocasaAdParams params) {
    return fotocasaAd(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/fotocasa/ad} with per-request options. */
  public ApiResponse fotocasaAd(FotocasaAdParams params, RequestOptions options) {
    return call("fotocasa_ad", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Fotocasa Property Search. Search Fotocasa listings by city or search URL. Returns prices, rooms, area, coordinates, and agency data via browser rendering (200 credits). Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/fotocasa/search}
   */
  public ApiResponse fotocasaSearch(FotocasaSearchParams params) {
    return fotocasaSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/fotocasa/search} with per-request options. */
  public ApiResponse fotocasaSearch(FotocasaSearchParams params, RequestOptions options) {
    return call("fotocasa_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Fox News Article. Read one Fox News story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/foxnews/article}
   */
  public ApiResponse foxnewsArticle(FoxnewsArticleParams params) {
    return foxnewsArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/foxnews/article} with per-request options. */
  public ApiResponse foxnewsArticle(FoxnewsArticleParams params, RequestOptions options) {
    return call("foxnews_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Fox News Search. List Fox News stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/foxnews/search}
   */
  public ApiResponse foxnewsSearch(FoxnewsSearchParams params) {
    return foxnewsSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/foxnews/search} with per-request options. */
  public ApiResponse foxnewsSearch(FoxnewsSearchParams params, RequestOptions options) {
    return call("foxnews_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * France 24 Article. Read one France 24 story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/france24/article}
   */
  public ApiResponse france24Article(France24ArticleParams params) {
    return france24Article(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/france24/article} with per-request options. */
  public ApiResponse france24Article(France24ArticleParams params, RequestOptions options) {
    return call("france24_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * France 24 Search. List France 24 stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/france24/search}
   */
  public ApiResponse france24Search(France24SearchParams params) {
    return france24Search(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/france24/search} with per-request options. */
  public ApiResponse france24Search(France24SearchParams params, RequestOptions options) {
    return call("france24_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * France Info Article. Read one France Info story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/franceinfo/article}
   */
  public ApiResponse franceinfoArticle(FranceinfoArticleParams params) {
    return franceinfoArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/franceinfo/article} with per-request options. */
  public ApiResponse franceinfoArticle(FranceinfoArticleParams params, RequestOptions options) {
    return call("franceinfo_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * France Info Search. List France Info stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/franceinfo/search}
   */
  public ApiResponse franceinfoSearch(FranceinfoSearchParams params) {
    return franceinfoSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/franceinfo/search} with per-request options. */
  public ApiResponse franceinfoSearch(FranceinfoSearchParams params, RequestOptions options) {
    return call("franceinfo_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Franchise Direct Franchise. Read one Franchise Direct profile: cash requirement, franchise fee, investment range, and training. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/franchisedirect/franchise}
   */
  public ApiResponse franchisedirectFranchise(FranchisedirectFranchiseParams params) {
    return franchisedirectFranchise(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/franchisedirect/franchise} with per-request options. */
  public ApiResponse franchisedirectFranchise(FranchisedirectFranchiseParams params, RequestOptions options) {
    return call("franchisedirect_franchise", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Franchise Direct Search. Search Franchise Direct listings by keyword or listing URL. Each card includes a USD cash figure and a numeric minimum. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/franchisedirect/search}
   */
  public ApiResponse franchisedirectSearch(FranchisedirectSearchParams params) {
    return franchisedirectSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/franchisedirect/search} with per-request options. */
  public ApiResponse franchisedirectSearch(FranchisedirectSearchParams params, RequestOptions options) {
    return call("franchisedirect_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * FreightWaves Article. Read one FreightWaves story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/freightwaves/article}
   */
  public ApiResponse freightwavesArticle(FreightwavesArticleParams params) {
    return freightwavesArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/freightwaves/article} with per-request options. */
  public ApiResponse freightwavesArticle(FreightwavesArticleParams params, RequestOptions options) {
    return call("freightwaves_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * FreightWaves Search. List FreightWaves stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/freightwaves/search}
   */
  public ApiResponse freightwavesSearch(FreightwavesSearchParams params) {
    return freightwavesSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/freightwaves/search} with per-request options. */
  public ApiResponse freightwavesSearch(FreightwavesSearchParams params, RequestOptions options) {
    return call("freightwaves_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Fressnapf Product. Read a Fressnapf Germany product sheet from its URL. Returns sku, GTIN, euro price, unit price, and pack variants. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/fressnapf/product}
   */
  public ApiResponse fressnapfProduct(FressnapfProductParams params) {
    return fressnapfProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/fressnapf/product} with per-request options. */
  public ApiResponse fressnapfProduct(FressnapfProductParams params, RequestOptions options) {
    return call("fressnapf_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Fressnapf Search. Search Fressnapf Germany by keyword or category URL. Returns product cards with euro prices and pagination. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/fressnapf/search}
   */
  public ApiResponse fressnapfSearch(FressnapfSearchParams params) {
    return fressnapfSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/fressnapf/search} with per-request options. */
  public ApiResponse fressnapfSearch(FressnapfSearchParams params, RequestOptions options) {
    return call("fressnapf_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * From Japan Auction. Retrieve one From Japan Yahoo auction, including the yen price, photos, and the translated title for the selected language. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/fromjapan/auction}
   */
  public ApiResponse fromjapanAuction(FromjapanAuctionParams params) {
    return fromjapanAuction(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/fromjapan/auction} with per-request options. */
  public ApiResponse fromjapanAuction(FromjapanAuctionParams params, RequestOptions options) {
    return call("fromjapan_auction", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * From Japan Search. Search From Japan across Yahoo auctions and Japanese shops, and return titles, yen prices, and the language of the storefront. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/fromjapan/search}
   */
  public ApiResponse fromjapanSearch(FromjapanSearchParams params) {
    return fromjapanSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/fromjapan/search} with per-request options. */
  public ApiResponse fromjapanSearch(FromjapanSearchParams params, RequestOptions options) {
    return call("fromjapan_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Funda Property. Read one Funda listing from its URL. You get the asking price, living area, and the feature groups. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/funda/property}
   */
  public ApiResponse fundaProperty(FundaPropertyParams params) {
    return fundaProperty(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/funda/property} with per-request options. */
  public ApiResponse fundaProperty(FundaPropertyParams params, RequestOptions options) {
    return call("funda_property", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Funda Search. Search Funda by place. Set offering to koop for sale or huur for rent, then page the listings. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/funda/search}
   */
  public ApiResponse fundaSearch(FundaSearchParams params) {
    return fundaSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/funda/search} with per-request options. */
  public ApiResponse fundaSearch(FundaSearchParams params, RequestOptions options) {
    return call("funda_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * G2 Product Info. Read a G2 product reviews page: rating, pricing, categories, alternatives, screenshots, and the reviews shown on the page. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/g2/product/info}
   */
  public ApiResponse g2ProductInfo(G2ProductInfoParams params) {
    return g2ProductInfo(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/g2/product/info} with per-request options. */
  public ApiResponse g2ProductInfo(G2ProductInfoParams params, RequestOptions options) {
    return call("g2_product_info", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Gamekult Article. Read one Gamekult story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/gamekult/article}
   */
  public ApiResponse gamekultArticle(GamekultArticleParams params) {
    return gamekultArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/gamekult/article} with per-request options. */
  public ApiResponse gamekultArticle(GamekultArticleParams params, RequestOptions options) {
    return call("gamekult_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Gamekult Search. List Gamekult stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/gamekult/search}
   */
  public ApiResponse gamekultSearch(GamekultSearchParams params) {
    return gamekultSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/gamekult/search} with per-request options. */
  public ApiResponse gamekultSearch(GamekultSearchParams params, RequestOptions options) {
    return call("gamekult_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * GitHub User Info. Retrieve public GitHub user profile data including bio, company, location, follower count, repositories, and associated email addresses. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/github/user/info}
   */
  public ApiResponse githubUserInfo(GithubUserInfoParams params) {
    return githubUserInfo(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/github/user/info} with per-request options. */
  public ApiResponse githubUserInfo(GithubUserInfoParams params, RequestOptions options) {
    return call("github_user_info", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Glassdoor Company Info. Get one Glassdoor company profile by URL or employer id (200 credits). Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/glassdoor/company/info}
   */
  public ApiResponse glassdoorCompanyInfo(GlassdoorCompanyInfoParams params) {
    return glassdoorCompanyInfo(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/glassdoor/company/info} with per-request options. */
  public ApiResponse glassdoorCompanyInfo(GlassdoorCompanyInfoParams params, RequestOptions options) {
    return call("glassdoor_company_info", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Glassdoor Company Search. Search Glassdoor employers by keyword across country sites (200 credits). Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/glassdoor/company/search}
   */
  public ApiResponse glassdoorCompanySearch(GlassdoorCompanySearchParams params) {
    return glassdoorCompanySearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/glassdoor/company/search} with per-request options. */
  public ApiResponse glassdoorCompanySearch(GlassdoorCompanySearchParams params, RequestOptions options) {
    return call("glassdoor_company_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Glassdoor Job Info. Get one Glassdoor job listing by URL or jl id. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/glassdoor/job/info}
   */
  public ApiResponse glassdoorJobInfo(GlassdoorJobInfoParams params) {
    return glassdoorJobInfo(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/glassdoor/job/info} with per-request options. */
  public ApiResponse glassdoorJobInfo(GlassdoorJobInfoParams params, RequestOptions options) {
    return call("glassdoor_job_info", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Glassdoor Job Search. Search Glassdoor jobs by keyword or SEO URL, with domain and filters (200 credits). Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/glassdoor/job/search}
   */
  public ApiResponse glassdoorJobSearch(GlassdoorJobSearchParams params) {
    return glassdoorJobSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/glassdoor/job/search} with per-request options. */
  public ApiResponse glassdoorJobSearch(GlassdoorJobSearchParams params, RequestOptions options) {
    return call("glassdoor_job_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * The Globe and Mail Article. Read one The Globe and Mail story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/globeandmail/article}
   */
  public ApiResponse globeandmailArticle(GlobeandmailArticleParams params) {
    return globeandmailArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/globeandmail/article} with per-request options. */
  public ApiResponse globeandmailArticle(GlobeandmailArticleParams params, RequestOptions options) {
    return call("globeandmail_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * The Globe and Mail Search. List The Globe and Mail stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/globeandmail/search}
   */
  public ApiResponse globeandmailSearch(GlobeandmailSearchParams params) {
    return globeandmailSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/globeandmail/search} with per-request options. */
  public ApiResponse globeandmailSearch(GlobeandmailSearchParams params, RequestOptions options) {
    return call("globeandmail_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * GlobeSt Article. Read one GlobeSt story: headline, byline, timestamps, and paragraphs. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/globest/article}
   */
  public ApiResponse globestArticle(GlobestArticleParams params) {
    return globestArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/globest/article} with per-request options. */
  public ApiResponse globestArticle(GlobestArticleParams params, RequestOptions options) {
    return call("globest_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * GlobeSt Search. List GlobeSt stories from the front page or a keyword. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/globest/search}
   */
  public ApiResponse globestSearch(GlobestSearchParams params) {
    return globestSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/globest/search} with per-request options. */
  public ApiResponse globestSearch(GlobestSearchParams params, RequestOptions options) {
    return call("globest_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * GOAT Prices. Read GOAT size prices for US, France, or the UK. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/goat/prices}
   */
  public ApiResponse goatPrices(GoatPricesParams params) {
    return goatPrices(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/goat/prices} with per-request options. */
  public ApiResponse goatPrices(GoatPricesParams params, RequestOptions options) {
    return call("goat_prices", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * GOAT Product. Read a GOAT product. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/goat/product}
   */
  public ApiResponse goatProduct(GoatProductParams params) {
    return goatProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/goat/product} with per-request options. */
  public ApiResponse goatProduct(GoatProductParams params, RequestOptions options) {
    return call("goat_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * GOAT Search. Search GOAT products. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/goat/search}
   */
  public ApiResponse goatSearch(GoatSearchParams params) {
    return goatSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/goat/search} with per-request options. */
  public ApiResponse goatSearch(GoatSearchParams params, RequestOptions options) {
    return call("goat_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * GOAT Trends. List trending GOAT products. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/goat/trends}
   */
  public ApiResponse goatTrends(GoatTrendsParams params) {
    return goatTrends(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/goat/trends} with per-request options. */
  public ApiResponse goatTrends(GoatTrendsParams params, RequestOptions options) {
    return call("goat_trends", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Goodreads Book. Read one Goodreads book by the numeric id from search, such as 44767458 for Dune. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/goodreads/book}
   */
  public ApiResponse goodreadsBook(GoodreadsBookParams params) {
    return goodreadsBook(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/goodreads/book} with per-request options. */
  public ApiResponse goodreadsBook(GoodreadsBookParams params, RequestOptions options) {
    return call("goodreads_book", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Goodreads Search. Search Goodreads books by keyword. pagination.next is a Goodreads search URL for the following page. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/goodreads/search}
   */
  public ApiResponse goodreadsSearch(GoodreadsSearchParams params) {
    return goodreadsSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/goodreads/search} with per-request options. */
  public ApiResponse goodreadsSearch(GoodreadsSearchParams params, RequestOptions options) {
    return call("goodreads_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Google Images. Google Images Scraper API – bringing the power of visual search to your fingertips. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/google/images}
   */
  public ApiResponse googleImages(GoogleImagesParams params) {
    return googleImages(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/google/images} with per-request options. */
  public ApiResponse googleImages(GoogleImagesParams params, RequestOptions options) {
    return call("google_images", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Google Jobs. Extract job listings from Google Careers for enhanced recruitment and market analysis. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/google/jobs}
   */
  public ApiResponse googleJobs(GoogleJobsParams params) {
    return googleJobs(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/google/jobs} with per-request options. */
  public ApiResponse googleJobs(GoogleJobsParams params, RequestOptions options) {
    return call("google_jobs", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Google Maps. Extract comprehensive company data from Google Maps for enhanced business insights. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/google/maps}
   */
  public ApiResponse googleMaps(GoogleMapsParams params) {
    return googleMaps(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/google/maps} with per-request options. */
  public ApiResponse googleMaps(GoogleMapsParams params, RequestOptions options) {
    return call("google_maps", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Google News. Extract real-time news articles from Google News with advanced filtering by topic, location, language, and pagination. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/google/news}
   */
  public ApiResponse googleNews(GoogleNewsParams params) {
    return googleNews(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/google/news} with per-request options. */
  public ApiResponse googleNews(GoogleNewsParams params, RequestOptions options) {
    return call("google_news", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Google Search. Scrape real-time Google search results with organic listings, knowledge graph, related searches, and advanced filters. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/google/search}
   */
  public ApiResponse googleSearch(GoogleSearchParams params) {
    return googleSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/google/search} with per-request options. */
  public ApiResponse googleSearch(GoogleSearchParams params, RequestOptions options) {
    return call("google_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Google AI Mode. Scrape real-time Google AI Mode answers: text_blocks, references, and shopping_results. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/google/search/ai}
   */
  public ApiResponse googleSearchAi(GoogleSearchAiParams params) {
    return googleSearchAi(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/google/search/ai} with per-request options. */
  public ApiResponse googleSearchAi(GoogleSearchAiParams params, RequestOptions options) {
    return call("google_search_ai", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Google Search Autocomplete. Retrieve real-time Google Search autocomplete suggestions for any query, with support for language and country localization. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/google/search/autocomplete}
   */
  public ApiResponse googleSearchAutocomplete(GoogleSearchAutocompleteParams params) {
    return googleSearchAutocomplete(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/google/search/autocomplete} with per-request options. */
  public ApiResponse googleSearchAutocomplete(GoogleSearchAutocompleteParams params, RequestOptions options) {
    return call("google_search_autocomplete", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Google Shopping. Search Google Shopping and retrieve structured product listings with prices, ratings, merchants, and product IDs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/google/shopping}
   */
  public ApiResponse googleShopping(GoogleShoppingParams params) {
    return googleShopping(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/google/shopping} with per-request options. */
  public ApiResponse googleShopping(GoogleShoppingParams params, RequestOptions options) {
    return call("google_shopping", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Google Videos. Scrape video results from Google Videos search including YouTube, Reddit, and other video platforms, with location and language support. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/google/videos}
   */
  public ApiResponse googleVideos(GoogleVideosParams params) {
    return googleVideos(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/google/videos} with per-request options. */
  public ApiResponse googleVideos(GoogleVideosParams params, RequestOptions options) {
    return call("google_videos", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Google Ads Transparency Ad. Get one Google Ads Transparency creative by URL: dates, impressions, platforms, regions, and the text read from the preview image (200 credits). Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/googleadstransparency/ad}
   */
  public ApiResponse googleadstransparencyAd(GoogleadstransparencyAdParams params) {
    return googleadstransparencyAd(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/googleadstransparency/ad} with per-request options. */
  public ApiResponse googleadstransparencyAd(GoogleadstransparencyAdParams params, RequestOptions options) {
    return call("googleadstransparency_ad", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Google Ads Transparency Search. Search the Google Ads Transparency Center by domain, advertiser, region, format, platform, and date. Returns creative cards and pagination (200 credits). Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/googleadstransparency/search}
   */
  public ApiResponse googleadstransparencySearch(GoogleadstransparencySearchParams params) {
    return googleadstransparencySearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/googleadstransparency/search} with per-request options. */
  public ApiResponse googleadstransparencySearch(GoogleadstransparencySearchParams params, RequestOptions options) {
    return call("googleadstransparency_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Grainger Product. Get a Grainger US or Canada product page: SKU, brand, price, images, description and specs via browser rendering. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/grainger/product}
   */
  public ApiResponse graingerProduct(GraingerProductParams params) {
    return graingerProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/grainger/product} with per-request options. */
  public ApiResponse graingerProduct(GraingerProductParams params, RequestOptions options) {
    return call("grainger_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Grainger Search. Search Grainger US or Canada by keyword, category URL or SKU. Returns product listings, category branches and suggestions via browser rendering. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/grainger/search}
   */
  public ApiResponse graingerSearch(GraingerSearchParams params) {
    return graingerSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/grainger/search} with per-request options. */
  public ApiResponse graingerSearch(GraingerSearchParams params, RequestOptions options) {
    return call("grainger_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Greenhouse Job. Fetch one Greenhouse job by board/id, such as discord/8806482002, or by a job-boards.greenhouse.io job URL. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/greenhouse/job}
   */
  public ApiResponse greenhouseJob(GreenhouseJobParams params) {
    return greenhouseJob(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/greenhouse/job} with per-request options. */
  public ApiResponse greenhouseJob(GreenhouseJobParams params, RequestOptions options) {
    return call("greenhouse_job", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Greenhouse Search. List jobs on a Greenhouse board. query is the board token, such as discord. keyword filters title and location. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/greenhouse/search}
   */
  public ApiResponse greenhouseSearch(GreenhouseSearchParams params) {
    return greenhouseSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/greenhouse/search} with per-request options. */
  public ApiResponse greenhouseSearch(GreenhouseSearchParams params, RequestOptions options) {
    return call("greenhouse_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Grist Article. Read one Grist story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/grist/article}
   */
  public ApiResponse gristArticle(GristArticleParams params) {
    return gristArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/grist/article} with per-request options. */
  public ApiResponse gristArticle(GristArticleParams params, RequestOptions options) {
    return call("grist_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Grist Search. List Grist stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/grist/search}
   */
  public ApiResponse gristSearch(GristSearchParams params) {
    return gristSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/grist/search} with per-request options. */
  public ApiResponse gristSearch(GristSearchParams params, RequestOptions options) {
    return call("grist_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Grocery Dive Article. Read one Grocery Dive story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/grocerydive/article}
   */
  public ApiResponse grocerydiveArticle(GrocerydiveArticleParams params) {
    return grocerydiveArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/grocerydive/article} with per-request options. */
  public ApiResponse grocerydiveArticle(GrocerydiveArticleParams params, RequestOptions options) {
    return call("grocerydive_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Grocery Dive Search. List Grocery Dive stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/grocerydive/search}
   */
  public ApiResponse grocerydiveSearch(GrocerydiveSearchParams params) {
    return grocerydiveSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/grocerydive/search} with per-request options. */
  public ApiResponse grocerydiveSearch(GrocerydiveSearchParams params, RequestOptions options) {
    return call("grocerydive_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * GSA eLibrary Contract. Read one GSA eLibrary contractor record from the contract URL returned by search. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/gsaelibrary/contract}
   */
  public ApiResponse gsaelibraryContract(GsaelibraryContractParams params) {
    return gsaelibraryContract(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/gsaelibrary/contract} with per-request options. */
  public ApiResponse gsaelibraryContract(GsaelibraryContractParams params, RequestOptions options) {
    return call("gsaelibrary_contract", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * GSA eLibrary Search. Search GSA eLibrary for schedule, SIN, and contract rows by keyword or by a full search URL. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/gsaelibrary/search}
   */
  public ApiResponse gsaelibrarySearch(GsaelibrarySearchParams params) {
    return gsaelibrarySearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/gsaelibrary/search} with per-request options. */
  public ApiResponse gsaelibrarySearch(GsaelibrarySearchParams params, RequestOptions options) {
    return call("gsaelibrary_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Guloggratis Ad. One Guloggratis classified. query is the full ad URL from a search result. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/guloggratis/ad}
   */
  public ApiResponse guloggratisAd(GuloggratisAdParams params) {
    return guloggratisAd(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/guloggratis/ad} with per-request options. */
  public ApiResponse guloggratisAd(GuloggratisAdParams params, RequestOptions options) {
    return call("guloggratis_ad", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Guloggratis Search. Guloggratis classifieds search. query is a keyword such as cykel, or a results URL. page starts at 1. Guloggratis, the Danish classifieds board. A keyword opens /s/q-{keyword}/. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/guloggratis/search}
   */
  public ApiResponse guloggratisSearch(GuloggratisSearchParams params) {
    return guloggratisSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/guloggratis/search} with per-request options. */
  public ApiResponse guloggratisSearch(GuloggratisSearchParams params, RequestOptions options) {
    return call("guloggratis_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Gumtree Ad. Read one Gumtree ad, including price, location, condition, and the published time. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/gumtree/ad}
   */
  public ApiResponse gumtreeAd(GumtreeAdParams params) {
    return gumtreeAd(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/gumtree/ad} with per-request options. */
  public ApiResponse gumtreeAd(GumtreeAdParams params, RequestOptions options) {
    return call("gumtree_ad", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Gumtree Search. List Gumtree classifieds for a keyword or a search URL, with price and location. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/gumtree/search}
   */
  public ApiResponse gumtreeSearch(GumtreeSearchParams params) {
    return gumtreeSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/gumtree/search} with per-request options. */
  public ApiResponse gumtreeSearch(GumtreeSearchParams params, RequestOptions options) {
    return call("gumtree_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Haaretz Article. Read one Haaretz story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/haaretz/article}
   */
  public ApiResponse haaretzArticle(HaaretzArticleParams params) {
    return haaretzArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/haaretz/article} with per-request options. */
  public ApiResponse haaretzArticle(HaaretzArticleParams params, RequestOptions options) {
    return call("haaretz_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Haaretz Search. List Haaretz stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/haaretz/search}
   */
  public ApiResponse haaretzSearch(HaaretzSearchParams params) {
    return haaretzSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/haaretz/search} with per-request options. */
  public ApiResponse haaretzSearch(HaaretzSearchParams params, RequestOptions options) {
    return call("haaretz_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Hacker News Item. Fetch one Hacker News story or comment by numeric id or item URL. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/hackernews/item}
   */
  public ApiResponse hackernewsItem(HackernewsItemParams params) {
    return hackernewsItem(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/hackernews/item} with per-request options. */
  public ApiResponse hackernewsItem(HackernewsItemParams params, RequestOptions options) {
    return call("hackernews_item", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Hacker News Search. Search Hacker News stories by keyword, or read the front page at news.ycombinator.com. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/hackernews/search}
   */
  public ApiResponse hackernewsSearch(HackernewsSearchParams params) {
    return hackernewsSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/hackernews/search} with per-request options. */
  public ApiResponse hackernewsSearch(HackernewsSearchParams params, RequestOptions options) {
    return call("hackernews_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Hacker News User. Fetch one Hacker News profile by username or profile URL. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/hackernews/user}
   */
  public ApiResponse hackernewsUser(HackernewsUserParams params) {
    return hackernewsUser(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/hackernews/user} with per-request options. */
  public ApiResponse hackernewsUser(HackernewsUserParams params, RequestOptions options) {
    return call("hackernews_user", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Healthcare Dive Article. Read one Healthcare Dive story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/healthcaredive/article}
   */
  public ApiResponse healthcarediveArticle(HealthcarediveArticleParams params) {
    return healthcarediveArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/healthcaredive/article} with per-request options. */
  public ApiResponse healthcarediveArticle(HealthcarediveArticleParams params, RequestOptions options) {
    return call("healthcaredive_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Healthcare Dive Search. List Healthcare Dive stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/healthcaredive/search}
   */
  public ApiResponse healthcarediveSearch(HealthcarediveSearchParams params) {
    return healthcarediveSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/healthcaredive/search} with per-request options. */
  public ApiResponse healthcarediveSearch(HealthcarediveSearchParams params, RequestOptions options) {
    return call("healthcaredive_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Hermès Product. Read a Hermès product page. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/hermes/product}
   */
  public ApiResponse hermesProduct(HermesProductParams params) {
    return hermesProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/hermes/product} with per-request options. */
  public ApiResponse hermesProduct(HermesProductParams params, RequestOptions options) {
    return call("hermes_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Hindustan Times Article. Read one Hindustan Times story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/hindustantimes/article}
   */
  public ApiResponse hindustantimesArticle(HindustantimesArticleParams params) {
    return hindustantimesArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/hindustantimes/article} with per-request options. */
  public ApiResponse hindustantimesArticle(HindustantimesArticleParams params, RequestOptions options) {
    return call("hindustantimes_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Hindustan Times Search. List Hindustan Times stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/hindustantimes/search}
   */
  public ApiResponse hindustantimesSearch(HindustantimesSearchParams params) {
    return hindustantimesSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/hindustantimes/search} with per-request options. */
  public ApiResponse hindustantimesSearch(HindustantimesSearchParams params, RequestOptions options) {
    return call("hindustantimes_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * H&amp;M Product. Read an H&amp;M product, including the selling price, colors, and sizes in stock. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/hm/product}
   */
  public ApiResponse hmProduct(HmProductParams params) {
    return hmProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/hm/product} with per-request options. */
  public ApiResponse hmProduct(HmProductParams params, RequestOptions options) {
    return call("hm_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * H&amp;M Search. Search H&amp;M by keyword and return product cards with the current selling price. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/hm/search}
   */
  public ApiResponse hmSearch(HmSearchParams params) {
    return hmSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/hm/search} with per-request options. */
  public ApiResponse hmSearch(HmSearchParams params, RequestOptions options) {
    return call("hm_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * The Hollywood Reporter Article. Read one The Hollywood Reporter story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/hollywoodreporter/article}
   */
  public ApiResponse hollywoodreporterArticle(HollywoodreporterArticleParams params) {
    return hollywoodreporterArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/hollywoodreporter/article} with per-request options. */
  public ApiResponse hollywoodreporterArticle(HollywoodreporterArticleParams params, RequestOptions options) {
    return call("hollywoodreporter_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * The Hollywood Reporter Search. List The Hollywood Reporter stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/hollywoodreporter/search}
   */
  public ApiResponse hollywoodreporterSearch(HollywoodreporterSearchParams params) {
    return hollywoodreporterSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/hollywoodreporter/search} with per-request options. */
  public ApiResponse hollywoodreporterSearch(HollywoodreporterSearchParams params, RequestOptions options) {
    return call("hollywoodreporter_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Homestra Ad. Retrieve detailed property listing data from Homestra, including price, size, location, features, photos, and nearby properties. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/homestra/ad}
   */
  public ApiResponse homestraAd(HomestraAdParams params) {
    return homestraAd(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/homestra/ad} with per-request options. */
  public ApiResponse homestraAd(HomestraAdParams params, RequestOptions options) {
    return call("homestra_ad", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Homestra Search. Search Homestra property listings using a direct search URL with filters, returning structured results with prices, sizes, locations, and photos. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/homestra/search}
   */
  public ApiResponse homestraSearch(HomestraSearchParams params) {
    return homestraSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/homestra/search} with per-request options. */
  public ApiResponse homestraSearch(HomestraSearchParams params, RequestOptions options) {
    return call("homestra_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * HousingWire Article. Read one HousingWire story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/housingwire/article}
   */
  public ApiResponse housingwireArticle(HousingwireArticleParams params) {
    return housingwireArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/housingwire/article} with per-request options. */
  public ApiResponse housingwireArticle(HousingwireArticleParams params, RequestOptions options) {
    return call("housingwire_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * HousingWire Search. List HousingWire stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/housingwire/search}
   */
  public ApiResponse housingwireSearch(HousingwireSearchParams params) {
    return housingwireSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/housingwire/search} with per-request options. */
  public ApiResponse housingwireSearch(HousingwireSearchParams params, RequestOptions options) {
    return call("housingwire_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * HR Dive Article. Read one HR Dive story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/hrdive/article}
   */
  public ApiResponse hrdiveArticle(HrdiveArticleParams params) {
    return hrdiveArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/hrdive/article} with per-request options. */
  public ApiResponse hrdiveArticle(HrdiveArticleParams params, RequestOptions options) {
    return call("hrdive_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * HR Dive Search. List HR Dive stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/hrdive/search}
   */
  public ApiResponse hrdiveSearch(HrdiveSearchParams params) {
    return hrdiveSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/hrdive/search} with per-request options. */
  public ApiResponse hrdiveSearch(HrdiveSearchParams params, RequestOptions options) {
    return call("hrdive_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * HuffPost Article. Read one HuffPost story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/huffpost/article}
   */
  public ApiResponse huffpostArticle(HuffpostArticleParams params) {
    return huffpostArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/huffpost/article} with per-request options. */
  public ApiResponse huffpostArticle(HuffpostArticleParams params, RequestOptions options) {
    return call("huffpost_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * HuffPost Search. List HuffPost stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/huffpost/search}
   */
  public ApiResponse huffpostSearch(HuffpostSearchParams params) {
    return huffpostSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/huffpost/search} with per-request options. */
  public ApiResponse huffpostSearch(HuffpostSearchParams params, RequestOptions options) {
    return call("huffpost_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Hugging Face Model. Read one public Hugging Face model by an id such as google-bert/bert-base-uncased. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/huggingface/model}
   */
  public ApiResponse huggingfaceModel(HuggingfaceModelParams params) {
    return huggingfaceModel(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/huggingface/model} with per-request options. */
  public ApiResponse huggingfaceModel(HuggingfaceModelParams params, RequestOptions options) {
    return call("huggingface_model", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Hugging Face Search. Search the public Hugging Face models API by keyword and follow pagination.next to the next cursor page. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/huggingface/search}
   */
  public ApiResponse huggingfaceSearch(HuggingfaceSearchParams params) {
    return huggingfaceSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/huggingface/search} with per-request options. */
  public ApiResponse huggingfaceSearch(HuggingfaceSearchParams params, RequestOptions options) {
    return call("huggingface_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Huuto Ad. One Huuto ad. query is the full /kohteet/ URL from search. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/huuto/ad}
   */
  public ApiResponse huutoAd(HuutoAdParams params) {
    return huutoAd(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/huuto/ad} with per-request options. */
  public ApiResponse huutoAd(HuutoAdParams params, RequestOptions options) {
    return call("huuto_ad", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Huuto Search. Auctions and buy-now ads on huuto.net. query is a keyword such as kirja, or a full search URL. page starts at 1. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/huuto/search}
   */
  public ApiResponse huutoSearch(HuutoSearchParams params) {
    return huutoSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/huuto/search} with per-request options. */
  public ApiResponse huutoSearch(HuutoSearchParams params, RequestOptions options) {
    return call("huuto_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Idealista Property. Extract full property details from an Idealista listing URL, including price, specs, photos by room, features, energy rating, and advertiser data. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/idealista/property}
   */
  public ApiResponse idealistaProperty(IdealistaPropertyParams params) {
    return idealistaProperty(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/idealista/property} with per-request options. */
  public ApiResponse idealistaProperty(IdealistaPropertyParams params, RequestOptions options) {
    return call("idealista_property", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Idealista Provinces. List the 50 Spanish provinces Idealista shows for homes for sale. Each row includes the sale search URL to pass as query to Idealista Search. Madrid is madrid-provincia. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/idealista/provinces}
   */
  public ApiResponse idealistaProvinces(IdealistaProvincesParams params) {
    return idealistaProvinces(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/idealista/provinces} with per-request options. */
  public ApiResponse idealistaProvinces(IdealistaProvincesParams params, RequestOptions options) {
    return call("idealista_provinces", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Idealista Search. Search Idealista listings from a search URL and retrieve prices, specs, photos, agency info, and pagination. Pass a province URL from /v2/idealista/provinces (results[].url) as query. Madrid is `https://www.idealista.com/venta-vivien… Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/idealista/search}
   */
  public ApiResponse idealistaSearch(IdealistaSearchParams params) {
    return idealistaSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/idealista/search} with per-request options. */
  public ApiResponse idealistaSearch(IdealistaSearchParams params, RequestOptions options) {
    return call("idealista_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Idealo Product. Get an Idealo product from Spain, France, or Germany. URL or product id. Offers, shipping, specs, and images via WebUnlocker (300 credits). Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/idealo/product}
   */
  public ApiResponse idealoProduct(IdealoProductParams params) {
    return idealoProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/idealo/product} with per-request options. */
  public ApiResponse idealoProduct(IdealoProductParams params, RequestOptions options) {
    return call("idealo_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Idealo Search. Search Idealo Spain, France, and Germany. Keyword or search URL. Prices, shipping, ratings, and pagination via WebUnlocker (300 credits). Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/idealo/search}
   */
  public ApiResponse idealoSearch(IdealoSearchParams params) {
    return idealoSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/idealo/search} with per-request options. */
  public ApiResponse idealoSearch(IdealoSearchParams params, RequestOptions options) {
    return call("idealo_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * IGN Article. Read one IGN story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/ign/article}
   */
  public ApiResponse ignArticle(IgnArticleParams params) {
    return ignArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/ign/article} with per-request options. */
  public ApiResponse ignArticle(IgnArticleParams params, RequestOptions options) {
    return call("ign_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * IGN Search. List IGN stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/ign/search}
   */
  public ApiResponse ignSearch(IgnSearchParams params) {
    return ignSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/ign/search} with per-request options. */
  public ApiResponse ignSearch(IgnSearchParams params, RequestOptions options) {
    return call("ign_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * IKEA Product. Extract full IKEA product details from a product URL, including price, gallery, variants, dimensions, and breadcrumb. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/ikea/product}
   */
  public ApiResponse ikeaProduct(IkeaProductParams params) {
    return ikeaProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/ikea/product} with per-request options. */
  public ApiResponse ikeaProduct(IkeaProductParams params, RequestOptions options) {
    return call("ikea_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * IKEA Search. Search IKEA products from a search URL and retrieve prices, ratings, dimensions, images, and pagination. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/ikea/search}
   */
  public ApiResponse ikeaSearch(IkeaSearchParams params) {
    return ikeaSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/ikea/search} with per-request options. */
  public ApiResponse ikeaSearch(IkeaSearchParams params, RequestOptions options) {
    return call("ikea_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * ImmobilienScout24 Property. Read one ImmobilienScout24 expose by URL or numeric id. You get cold rent or purchase price, address, and area. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/immobilienscout24/property}
   */
  public ApiResponse immobilienscout24Property(Immobilienscout24PropertyParams params) {
    return immobilienscout24Property(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/immobilienscout24/property} with per-request options. */
  public ApiResponse immobilienscout24Property(Immobilienscout24PropertyParams params, RequestOptions options) {
    return call("immobilienscout24_property", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * ImmobilienScout24 Search. Search ImmobilienScout24 by region and property type. real_estate_type covers rent, buy, house, and land. Page with pagenumber. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/immobilienscout24/search}
   */
  public ApiResponse immobilienscout24Search(Immobilienscout24SearchParams params) {
    return immobilienscout24Search(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/immobilienscout24/search} with per-request options. */
  public ApiResponse immobilienscout24Search(Immobilienscout24SearchParams params, RequestOptions options) {
    return call("immobilienscout24_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * ImmoScout24 Switzerland Search. Search ImmoScout24.ch listings by city or search URL and retrieve the CHF price, rooms, living area, and address. Property pages are not available. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/immoscout24ch/search}
   */
  public ApiResponse immoscout24chSearch(Immoscout24chSearchParams params) {
    return immoscout24chSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/immoscout24ch/search} with per-request options. */
  public ApiResponse immoscout24chSearch(Immoscout24chSearchParams params, RequestOptions options) {
    return call("immoscout24ch_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Immowelt Property. Extract full property details from an Immowelt listing URL, including price, specs, photo gallery, energy certificate, location, and contact data. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/immowelt/property}
   */
  public ApiResponse immoweltProperty(ImmoweltPropertyParams params) {
    return immoweltProperty(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/immowelt/property} with per-request options. */
  public ApiResponse immoweltProperty(ImmoweltPropertyParams params, RequestOptions options) {
    return call("immowelt_property", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Immowelt Search. Search Immowelt listings from a search URL and retrieve prices, specs, photos, agency info, and pagination. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/immowelt/search}
   */
  public ApiResponse immoweltSearch(ImmoweltSearchParams params) {
    return immoweltSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/immowelt/search} with per-request options. */
  public ApiResponse immoweltSearch(ImmoweltSearchParams params, RequestOptions options) {
    return call("immowelt_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * ImoveisWeb Property. Read one Imobiliária Aquários listing from its imoveisweb.com.br URL. price_display is rebuilt from the asking amount. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/imoveisweb/property}
   */
  public ApiResponse imoveiswebProperty(ImoveiswebPropertyParams params) {
    return imoveiswebProperty(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/imoveisweb/property} with per-request options. */
  public ApiResponse imoveiswebProperty(ImoveiswebPropertyParams params, RequestOptions options) {
    return call("imoveisweb_property", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * ImoveisWeb Search. Search the Imobiliária Aquários catalog on imoveisweb.com.br. Pass a catalog name such as casas. price_display is rebuilt from the asking amount. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/imoveisweb/search}
   */
  public ApiResponse imoveiswebSearch(ImoveiswebSearchParams params) {
    return imoveiswebSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/imoveisweb/search} with per-request options. */
  public ApiResponse imoveiswebSearch(ImoveiswebSearchParams params, RequestOptions options) {
    return call("imoveisweb_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Indeed Company Info. Indeed Company Info API. Full employer profile by slug or URL. Browser rendering returns headcount, revenue, industry and FAQ or review blocks. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/indeed/company/info}
   */
  public ApiResponse indeedCompanyInfo(IndeedCompanyInfoParams params) {
    return indeedCompanyInfo(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/indeed/company/info} with per-request options. */
  public ApiResponse indeedCompanyInfo(IndeedCompanyInfoParams params, RequestOptions options) {
    return call("indeed_company_info", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Indeed Company Search. Indeed Company Search API. Search fr.indeed.com employer profiles by keyword or URL. Browser rendering returns ratings, industry and profile links. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/indeed/company/search}
   */
  public ApiResponse indeedCompanySearch(IndeedCompanySearchParams params) {
    return indeedCompanySearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/indeed/company/search} with per-request options. */
  public ApiResponse indeedCompanySearch(IndeedCompanySearchParams params, RequestOptions options) {
    return call("indeed_company_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Indeed Job Info. Indeed Job Info API. Fetch a full job posting by viewjob URL, sponsored click URL or job key. Browser rendering returns description and structured salary. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/indeed/job/info}
   */
  public ApiResponse indeedJobInfo(IndeedJobInfoParams params) {
    return indeedJobInfo(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/indeed/job/info} with per-request options. */
  public ApiResponse indeedJobInfo(IndeedJobInfoParams params, RequestOptions options) {
    return call("indeed_job_info", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Indeed Job Salary. Indeed Job Salary API. Career salary aggregates by job title slug or URL. Browser rendering returns median, percentiles and top paying cities. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/indeed/job/salary}
   */
  public ApiResponse indeedJobSalary(IndeedJobSalaryParams params) {
    return indeedJobSalary(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/indeed/job/salary} with per-request options. */
  public ApiResponse indeedJobSalary(IndeedJobSalaryParams params, RequestOptions options) {
    return call("indeed_job_salary", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Indeed Job Search. Indeed Job Search API. Search fr.indeed.com job listings by keyword or URL. Browser rendering returns cards with salary snippets and pagination. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/indeed/job/search}
   */
  public ApiResponse indeedJobSearch(IndeedJobSearchParams params) {
    return indeedJobSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/indeed/job/search} with per-request options. */
  public ApiResponse indeedJobSearch(IndeedJobSearchParams params, RequestOptions options) {
    return call("indeed_job_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * The Independent Article. Read one The Independent story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/independent/article}
   */
  public ApiResponse independentArticle(IndependentArticleParams params) {
    return independentArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/independent/article} with per-request options. */
  public ApiResponse independentArticle(IndependentArticleParams params, RequestOptions options) {
    return call("independent_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * The Independent Search. List The Independent stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/independent/search}
   */
  public ApiResponse independentSearch(IndependentSearchParams params) {
    return independentSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/independent/search} with per-request options. */
  public ApiResponse independentSearch(IndependentSearchParams params, RequestOptions options) {
    return call("independent_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Indie Hackers Product. Fetch one Indie Hackers product, including tagline, website, revenue, founders, and milestones. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/indiehackers/product}
   */
  public ApiResponse indiehackersProduct(IndiehackersProductParams params) {
    return indiehackersProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/indiehackers/product} with per-request options. */
  public ApiResponse indiehackersProduct(IndiehackersProductParams params, RequestOptions options) {
    return call("indiehackers_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Indie Hackers Search. Search Indie Hackers products by keyword or slug, or list the public product directory. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/indiehackers/search}
   */
  public ApiResponse indiehackersSearch(IndiehackersSearchParams params) {
    return indiehackersSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/indiehackers/search} with per-request options. */
  public ApiResponse indiehackersSearch(IndiehackersSearchParams params, RequestOptions options) {
    return call("indiehackers_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Inet Product. Read one Inet.se product by article number or URL, including SEK price, specs, and warehouse stock. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/inet/product}
   */
  public ApiResponse inetProduct(InetProductParams params) {
    return inetProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/inet/product} with per-request options. */
  public ApiResponse inetProduct(InetProductParams params, RequestOptions options) {
    return call("inet_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Inet Search. Search Inet.se by keyword or category. Prices are inc-VAT SEK, with the next page URL when more results exist. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/inet/search}
   */
  public ApiResponse inetSearch(InetSearchParams params) {
    return inetSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/inet/search} with per-request options. */
  public ApiResponse inetSearch(InetSearchParams params, RequestOptions options) {
    return call("inet_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Inkstick Article. Read one Inkstick story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/inkstick/article}
   */
  public ApiResponse inkstickArticle(InkstickArticleParams params) {
    return inkstickArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/inkstick/article} with per-request options. */
  public ApiResponse inkstickArticle(InkstickArticleParams params, RequestOptions options) {
    return call("inkstick_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Inkstick Search. List Inkstick stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/inkstick/search}
   */
  public ApiResponse inkstickSearch(InkstickSearchParams params) {
    return inkstickSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/inkstick/search} with per-request options. */
  public ApiResponse inkstickSearch(InkstickSearchParams params, RequestOptions options) {
    return call("inkstick_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Inman Article. Read one Inman story: headline, byline, timestamps, and paragraphs. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/inman/article}
   */
  public ApiResponse inmanArticle(InmanArticleParams params) {
    return inmanArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/inman/article} with per-request options. */
  public ApiResponse inmanArticle(InmanArticleParams params, RequestOptions options) {
    return call("inman_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Inman Search. List Inman stories from the front page or a keyword. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/inman/search}
   */
  public ApiResponse inmanSearch(InmanSearchParams params) {
    return inmanSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/inman/search} with per-request options. */
  public ApiResponse inmanSearch(InmanSearchParams params, RequestOptions options) {
    return call("inman_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Inmuebles24 Ad. Read one Inmuebles24 listing from its URL. Returns the price, the covered area, the address and the full listing text. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/inmuebles24/ad}
   */
  public ApiResponse inmuebles24Ad(Inmuebles24AdParams params) {
    return inmuebles24Ad(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/inmuebles24/ad} with per-request options. */
  public ApiResponse inmuebles24Ad(Inmuebles24AdParams params, RequestOptions options) {
    return call("inmuebles24_ad", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Inmuebles24 Search. Search Inmuebles24 listings by place or results URL. Returns price, location, area and pagination. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/inmuebles24/search}
   */
  public ApiResponse inmuebles24Search(Inmuebles24SearchParams params) {
    return inmuebles24Search(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/inmuebles24/search} with per-request options. */
  public ApiResponse inmuebles24Search(Inmuebles24SearchParams params, RequestOptions options) {
    return call("inmuebles24_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Inside Climate News Article. Read one Inside Climate News story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/insideclimatenews/article}
   */
  public ApiResponse insideclimatenewsArticle(InsideclimatenewsArticleParams params) {
    return insideclimatenewsArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/insideclimatenews/article} with per-request options. */
  public ApiResponse insideclimatenewsArticle(InsideclimatenewsArticleParams params, RequestOptions options) {
    return call("insideclimatenews_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Inside Climate News Search. List Inside Climate News stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/insideclimatenews/search}
   */
  public ApiResponse insideclimatenewsSearch(InsideclimatenewsSearchParams params) {
    return insideclimatenewsSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/insideclimatenews/search} with per-request options. */
  public ApiResponse insideclimatenewsSearch(InsideclimatenewsSearchParams params, RequestOptions options) {
    return call("insideclimatenews_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Instagram Post Info. Monitor competitors and market trends by scraping Instagram posts for valuable data. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/instagram/post/info}
   */
  public ApiResponse instagramPostInfo(InstagramPostInfoParams params) {
    return instagramPostInfo(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/instagram/post/info} with per-request options. */
  public ApiResponse instagramPostInfo(InstagramPostInfoParams params, RequestOptions options) {
    return call("instagram_post_info", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Instagram User Info. Gather user insights efficiently from Instagram for targeted marketing strategies. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/instagram/user/info}
   */
  public ApiResponse instagramUserInfo(InstagramUserInfoParams params) {
    return instagramUserInfo(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/instagram/user/info} with per-request options. */
  public ApiResponse instagramUserInfo(InstagramUserInfoParams params, RequestOptions options) {
    return call("instagram_user_info", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Intermarché Product. Read one Intermarché product for a chosen store. Pass an EAN or a product URL plus the shop id. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/intermarche/product}
   */
  public ApiResponse intermarcheProduct(IntermarcheProductParams params) {
    return intermarcheProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/intermarche/product} with per-request options. */
  public ApiResponse intermarcheProduct(IntermarcheProductParams params, RequestOptions options) {
    return call("intermarche_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Intermarché Search. Search Intermarché groceries for one store. Pass a keyword and the shop id from the store finder, then page the aisle. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/intermarche/search}
   */
  public ApiResponse intermarcheSearch(IntermarcheSearchParams params) {
    return intermarcheSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/intermarche/search} with per-request options. */
  public ApiResponse intermarcheSearch(IntermarcheSearchParams params, RequestOptions options) {
    return call("intermarche_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Intersport Product. Read one Intersport product from its URL. You get price, brand, and the product details. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/intersport/product}
   */
  public ApiResponse intersportProduct(IntersportProductParams params) {
    return intersportProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/intersport/product} with per-request options. */
  public ApiResponse intersportProduct(IntersportProductParams params, RequestOptions options) {
    return call("intersport_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Intersport Search. Search Intersport by keyword and page the sports grid. Cards include title, price, and product link. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/intersport/search}
   */
  public ApiResponse intersportSearch(IntersportSearchParams params) {
    return intersportSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/intersport/search} with per-request options. */
  public ApiResponse intersportSearch(IntersportSearchParams params, RequestOptions options) {
    return call("intersport_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * JamesEdition Property. Read one JamesEdition listing from its URL. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/jamesedition/property}
   */
  public ApiResponse jameseditionProperty(JameseditionPropertyParams params) {
    return jameseditionProperty(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/jamesedition/property} with per-request options. */
  public ApiResponse jameseditionProperty(JameseditionPropertyParams params, RequestOptions options) {
    return call("jamesedition_property", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * JamesEdition Search. Search JamesEdition luxury homes by keyword or by a results URL. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/jamesedition/search}
   */
  public ApiResponse jameseditionSearch(JameseditionSearchParams params) {
    return jameseditionSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/jamesedition/search} with per-request options. */
  public ApiResponse jameseditionSearch(JameseditionSearchParams params, RequestOptions options) {
    return call("jamesedition_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Jeune Afrique Article. Read one Jeune Afrique story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/jeuneafrique/article}
   */
  public ApiResponse jeuneafriqueArticle(JeuneafriqueArticleParams params) {
    return jeuneafriqueArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/jeuneafrique/article} with per-request options. */
  public ApiResponse jeuneafriqueArticle(JeuneafriqueArticleParams params, RequestOptions options) {
    return call("jeuneafrique_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Jeune Afrique Search. List Jeune Afrique stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/jeuneafrique/search}
   */
  public ApiResponse jeuneafriqueSearch(JeuneafriqueSearchParams params) {
    return jeuneafriqueSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/jeuneafrique/search} with per-request options. */
  public ApiResponse jeuneafriqueSearch(JeuneafriqueSearchParams params, RequestOptions options) {
    return call("jeuneafrique_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Jeuxvideo.com Article. Read one Jeuxvideo.com story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/jeuxvideo/article}
   */
  public ApiResponse jeuxvideoArticle(JeuxvideoArticleParams params) {
    return jeuxvideoArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/jeuxvideo/article} with per-request options. */
  public ApiResponse jeuxvideoArticle(JeuxvideoArticleParams params, RequestOptions options) {
    return call("jeuxvideo_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Jeuxvideo.com Search. List Jeuxvideo.com stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/jeuxvideo/search}
   */
  public ApiResponse jeuxvideoSearch(JeuxvideoSearchParams params) {
    return jeuxvideoSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/jeuxvideo/search} with per-request options. */
  public ApiResponse jeuxvideoSearch(JeuxvideoSearchParams params, RequestOptions options) {
    return call("jeuxvideo_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Jobs. Poll the status, progress (0–100) and result of a job started with is_async=true. Credit cost: 0 credits per call (free of charge). Polling consumes no credits (the originating call is billed once, when the job completes, including a job ending in 404 unless the endpoint says a 404 is not billed). It does not count against your API key's request quotas and stays available once a quota is reached; it does count toward your rate limits.
   *
   * <p>{@code GET /v1/jobs/{id}}
   */
  public ApiResponse jobs(JobsParams params) {
    return jobs(params, RequestOptions.defaults());
  }

  /** {@code GET /v1/jobs/{id}} with per-request options. */
  public ApiResponse jobs(JobsParams params, RequestOptions options) {
    return call("jobs", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Jófogás Ad. Read one Jófogás ad, including its price, location, date, description, images, and seller. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/jofogas/ad}
   */
  public ApiResponse jofogasAd(JofogasAdParams params) {
    return jofogasAd(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/jofogas/ad} with per-request options. */
  public ApiResponse jofogasAd(JofogasAdParams params, RequestOptions options) {
    return call("jofogas_ad", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Jófogás Search. List Jófogás classifieds for a keyword or a search URL, with price, location, and the date the card publishes. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/jofogas/search}
   */
  public ApiResponse jofogasSearch(JofogasSearchParams params) {
    return jofogasSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/jofogas/search} with per-request options. */
  public ApiResponse jofogasSearch(JofogasSearchParams params, RequestOptions options) {
    return call("jofogas_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Joybuy Product. Extract one Joybuy product from its URL or SKU: price, currency, stock, images, GTIN, categories, specifications and delivery. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/joybuy/product}
   */
  public ApiResponse joybuyProduct(JoybuyProductParams params) {
    return joybuyProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/joybuy/product} with per-request options. */
  public ApiResponse joybuyProduct(JoybuyProductParams params, RequestOptions options) {
    return call("joybuy_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Joybuy Search. Search Joybuy product cards from a keyword or a search URL. Returns the SKU, URL, price, currency, brand, stock, rating and pagination. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/joybuy/search}
   */
  public ApiResponse joybuySearch(JoybuySearchParams params) {
    return joybuySearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/joybuy/search} with per-request options. */
  public ApiResponse joybuySearch(JoybuySearchParams params, RequestOptions options) {
    return call("joybuy_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * KFF Health News Article. Read one KFF Health News story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/kffhealthnews/article}
   */
  public ApiResponse kffhealthnewsArticle(KffhealthnewsArticleParams params) {
    return kffhealthnewsArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/kffhealthnews/article} with per-request options. */
  public ApiResponse kffhealthnewsArticle(KffhealthnewsArticleParams params, RequestOptions options) {
    return call("kffhealthnews_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * KFF Health News Search. List KFF Health News stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/kffhealthnews/search}
   */
  public ApiResponse kffhealthnewsSearch(KffhealthnewsSearchParams params) {
    return kffhealthnewsSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/kffhealthnews/search} with per-request options. */
  public ApiResponse kffhealthnewsSearch(KffhealthnewsSearchParams params, RequestOptions options) {
    return call("kffhealthnews_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Kick User Info. Retrieve complete public channel data from Kick including streamer profile, follower count, live status, and recent categories. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/kick/user/info}
   */
  public ApiResponse kickUserInfo(KickUserInfoParams params) {
    return kickUserInfo(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/kick/user/info} with per-request options. */
  public ApiResponse kickUserInfo(KickUserInfoParams params, RequestOptions options) {
    return call("kick_user_info", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Kijiji Ad. Read one Kijiji ad from its id or URL. You get the asking price, the title, and the city. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/kijiji/ad}
   */
  public ApiResponse kijijiAd(KijijiAdParams params) {
    return kijijiAd(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/kijiji/ad} with per-request options. */
  public ApiResponse kijijiAd(KijijiAdParams params, RequestOptions options) {
    return call("kijiji_ad", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Kijiji Search. Search Kijiji with a results URL or a city and category. Language can be English or French. Page through classified ads. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/kijiji/search}
   */
  public ApiResponse kijijiSearch(KijijiSearchParams params) {
    return kijijiSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/kijiji/search} with per-request options. */
  public ApiResponse kijijiSearch(KijijiSearchParams params, RequestOptions options) {
    return call("kijiji_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Kleinanzeigen Ad. Read one Kleinanzeigen ad, including its price, location, date, description, images, and seller. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/kleinanzeigen/ad}
   */
  public ApiResponse kleinanzeigenAd(KleinanzeigenAdParams params) {
    return kleinanzeigenAd(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/kleinanzeigen/ad} with per-request options. */
  public ApiResponse kleinanzeigenAd(KleinanzeigenAdParams params, RequestOptions options) {
    return call("kleinanzeigen_ad", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Kleinanzeigen Search. List Kleinanzeigen classifieds for a keyword or a search URL, with price, location, and the date the card shows. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/kleinanzeigen/search}
   */
  public ApiResponse kleinanzeigenSearch(KleinanzeigenSearchParams params) {
    return kleinanzeigenSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/kleinanzeigen/search} with per-request options. */
  public ApiResponse kleinanzeigenSearch(KleinanzeigenSearchParams params, RequestOptions options) {
    return call("kleinanzeigen_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Komplett Product. One product on komplett.no. query is the full product URL. Prices stay in NOK. iPhone 18 Pro 256GB burgundy is 15990 NOK, displayed 15 990,-, brand Apple, availability 20+ stk. på lager. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/komplett/product}
   */
  public ApiResponse komplettProduct(KomplettProductParams params) {
    return komplettProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/komplett/product} with per-request options. */
  public ApiResponse komplettProduct(KomplettProductParams params, RequestOptions options) {
    return call("komplett_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Komplett Search. Search komplett.no. query is a keyword such as iphone, or a full search URL. Prices stay in NOK. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/komplett/search}
   */
  public ApiResponse komplettSearch(KomplettSearchParams params) {
    return komplettSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/komplett/search} with per-request options. */
  public ApiResponse komplettSearch(KomplettSearchParams params, RequestOptions options) {
    return call("komplett_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * The Korea Herald Article. Read one The Korea Herald story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/koreaherald/article}
   */
  public ApiResponse koreaheraldArticle(KoreaheraldArticleParams params) {
    return koreaheraldArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/koreaherald/article} with per-request options. */
  public ApiResponse koreaheraldArticle(KoreaheraldArticleParams params, RequestOptions options) {
    return call("koreaherald_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * The Korea Herald Search. List The Korea Herald stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/koreaherald/search}
   */
  public ApiResponse koreaheraldSearch(KoreaheraldSearchParams params) {
    return koreaheraldSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/koreaherald/search} with per-request options. */
  public ApiResponse koreaheraldSearch(KoreaheraldSearchParams params, RequestOptions options) {
    return call("koreaherald_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Kotaku Article. Read one Kotaku story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/kotaku/article}
   */
  public ApiResponse kotakuArticle(KotakuArticleParams params) {
    return kotakuArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/kotaku/article} with per-request options. */
  public ApiResponse kotakuArticle(KotakuArticleParams params, RequestOptions options) {
    return call("kotaku_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Kotaku Search. List Kotaku stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/kotaku/search}
   */
  public ApiResponse kotakuSearch(KotakuSearchParams params) {
    return kotakuSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/kotaku/search} with per-request options. */
  public ApiResponse kotakuSearch(KotakuSearchParams params, RequestOptions options) {
    return call("kotaku_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Krebs on Security Article. Read one Krebs on Security story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/krebs/article}
   */
  public ApiResponse krebsArticle(KrebsArticleParams params) {
    return krebsArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/krebs/article} with per-request options. */
  public ApiResponse krebsArticle(KrebsArticleParams params, RequestOptions options) {
    return call("krebs_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Krebs on Security Search. List Krebs on Security stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/krebs/search}
   */
  public ApiResponse krebsSearch(KrebsSearchParams params) {
    return krebsSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/krebs/search} with per-request options. */
  public ApiResponse krebsSearch(KrebsSearchParams params, RequestOptions options) {
    return call("krebs_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Kroger Product. Read one Kroger product by UPC. The sheet uses the same default store as search. You get the shelf price and the previous price when Kroger shows one. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/kroger/product}
   */
  public ApiResponse krogerProduct(KrogerProductParams params) {
    return krogerProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/kroger/product} with per-request options. */
  public ApiResponse krogerProduct(KrogerProductParams params, RequestOptions options) {
    return call("kroger_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Kroger Search. Search Kroger groceries by keyword and page the results. Prices come from the default pickup store returned in the response. A location id you pass is not applied. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/kroger/search}
   */
  public ApiResponse krogerSearch(KrogerSearchParams params) {
    return krogerSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/kroger/search} with per-request options. */
  public ApiResponse krogerSearch(KrogerSearchParams params, RequestOptions options) {
    return call("kroger_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * La Croix Article. Read one La Croix story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/lacroix/article}
   */
  public ApiResponse lacroixArticle(LacroixArticleParams params) {
    return lacroixArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/lacroix/article} with per-request options. */
  public ApiResponse lacroixArticle(LacroixArticleParams params, RequestOptions options) {
    return call("lacroix_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * La Croix Search. List La Croix stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/lacroix/search}
   */
  public ApiResponse lacroixSearch(LacroixSearchParams params) {
    return lacroixSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/lacroix/search} with per-request options. */
  public ApiResponse lacroixSearch(LacroixSearchParams params, RequestOptions options) {
    return call("lacroix_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Lamudi Ad. Get a full Lamudi listing by URL: price, area, amenities, coordinates, images, and agent (browser rendering, 200 credits). Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/lamudi/ad}
   */
  public ApiResponse lamudiAd(LamudiAdParams params) {
    return lamudiAd(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/lamudi/ad} with per-request options. */
  public ApiResponse lamudiAd(LamudiAdParams params, RequestOptions options) {
    return call("lamudi_ad", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Lamudi Search. Search Lamudi Philippines and Indonesia listings. Pass a search URL in query, or use location and filters. Prices, area, rooms, coordinates, tags, and pagination via browser rendering (200 credits). Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/lamudi/search}
   */
  public ApiResponse lamudiSearch(LamudiSearchParams params) {
    return lamudiSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/lamudi/search} with per-request options. */
  public ApiResponse lamudiSearch(LamudiSearchParams params, RequestOptions options) {
    return call("lamudi_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Los Angeles Times Article. Read one Los Angeles Times story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/latimes/article}
   */
  public ApiResponse latimesArticle(LatimesArticleParams params) {
    return latimesArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/latimes/article} with per-request options. */
  public ApiResponse latimesArticle(LatimesArticleParams params, RequestOptions options) {
    return call("latimes_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Los Angeles Times Search. List Los Angeles Times stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/latimes/search}
   */
  public ApiResponse latimesSearch(LatimesSearchParams params) {
    return latimesSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/latimes/search} with per-request options. */
  public ApiResponse latimesSearch(LatimesSearchParams params, RequestOptions options) {
    return call("latimes_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Launching Next Search. List Launching Next startups from a topic keyword or a listing page URL. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/launchingnext/search}
   */
  public ApiResponse launchingnextSearch(LaunchingnextSearchParams params) {
    return launchingnextSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/launchingnext/search} with per-request options. */
  public ApiResponse launchingnextSearch(LaunchingnextSearchParams params, RequestOptions options) {
    return call("launchingnext_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Launching Next Startup. Fetch one Launching Next startup, including tagline, website, publish date, and screenshots. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/launchingnext/startup}
   */
  public ApiResponse launchingnextStartup(LaunchingnextStartupParams params) {
    return launchingnextStartup(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/launchingnext/startup} with per-request options. */
  public ApiResponse launchingnextStartup(LaunchingnextStartupParams params, RequestOptions options) {
    return call("launchingnext_startup", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Leboncoin Ad. Extract full details from a Leboncoin ad including price, location, attributes, seller info, and images. Returns structured JSON by default, or raw HTML on demand. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/leboncoin/ad}
   */
  public ApiResponse leboncoinAd(LeboncoinAdParams params) {
    return leboncoinAd(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/leboncoin/ad} with per-request options. */
  public ApiResponse leboncoinAd(LeboncoinAdParams params, RequestOptions options) {
    return call("leboncoin_ad", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Leboncoin Search. Scrape Leboncoin search results or category pages by URL, returning paginated listings with price, location, and attributes. Returns structured JSON. return_page_source is deprecated and returns 400. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/leboncoin/search}
   */
  public ApiResponse leboncoinSearch(LeboncoinSearchParams params) {
    return leboncoinSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/leboncoin/search} with per-request options. */
  public ApiResponse leboncoinSearch(LeboncoinSearchParams params, RequestOptions options) {
    return call("leboncoin_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Leboncoin Search API. Search Leboncoin listings via structured POST API with advanced filters for category, location, price range, seller type, and sorting. Credit cost: 100 credits per call.
   *
   * <p>{@code POST /v2/leboncoin/search_api}
   */
  public ApiResponse leboncoinSearchApi(LeboncoinSearchApiParams params) {
    return leboncoinSearchApi(params, RequestOptions.defaults());
  }

  /** {@code POST /v2/leboncoin/search_api} with per-request options. */
  public ApiResponse leboncoinSearchApi(LeboncoinSearchApiParams params, RequestOptions options) {
    return call("leboncoin_search_api", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Le Figaro Article. Read one Le Figaro story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/lefigaro/article}
   */
  public ApiResponse lefigaroArticle(LefigaroArticleParams params) {
    return lefigaroArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/lefigaro/article} with per-request options. */
  public ApiResponse lefigaroArticle(LefigaroArticleParams params, RequestOptions options) {
    return call("lefigaro_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Le Figaro Search. List Le Figaro stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/lefigaro/search}
   */
  public ApiResponse lefigaroSearch(LefigaroSearchParams params) {
    return lefigaroSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/lefigaro/search} with per-request options. */
  public ApiResponse lefigaroSearch(LefigaroSearchParams params, RequestOptions options) {
    return call("lefigaro_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * LEGO Product. Read a LEGO set on www.lego.com, including the selling price and whether it can be added to the cart. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/lego/product}
   */
  public ApiResponse legoProduct(LegoProductParams params) {
    return legoProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/lego/product} with per-request options. */
  public ApiResponse legoProduct(LegoProductParams params, RequestOptions options) {
    return call("lego_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * LEGO Search. Search a LEGO shop on www.lego.com and return set cards with the selling price. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/lego/search}
   */
  public ApiResponse legoSearch(LegoSearchParams params) {
    return legoSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/lego/search} with per-request options. */
  public ApiResponse legoSearch(LegoSearchParams params, RequestOptions options) {
    return call("lego_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Le Monde Article. Read one Le Monde story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/lemonde/article}
   */
  public ApiResponse lemondeArticle(LemondeArticleParams params) {
    return lemondeArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/lemonde/article} with per-request options. */
  public ApiResponse lemondeArticle(LemondeArticleParams params, RequestOptions options) {
    return call("lemonde_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Le Monde Search. List Le Monde stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/lemonde/search}
   */
  public ApiResponse lemondeSearch(LemondeSearchParams params) {
    return lemondeSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/lemonde/search} with per-request options. */
  public ApiResponse lemondeSearch(LemondeSearchParams params, RequestOptions options) {
    return call("lemonde_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Lenovo Product. Extract a Lenovo product page by URL: id, name, price, currency, availability, images, and description (browser rendering, 200 credits). Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/lenovo/product}
   */
  public ApiResponse lenovoProduct(LenovoProductParams params) {
    return lenovoProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/lenovo/product} with per-request options. */
  public ApiResponse lenovoProduct(LenovoProductParams params, RequestOptions options) {
    return call("lenovo_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Lenovo Search. Search Lenovo products by keyword or listing URL. Returns product id, price, currency, series, and availability via browser rendering (200 credits). Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/lenovo/search}
   */
  public ApiResponse lenovoSearch(LenovoSearchParams params) {
    return lenovoSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/lenovo/search} with per-request options. */
  public ApiResponse lenovoSearch(LenovoSearchParams params, RequestOptions options) {
    return call("lenovo_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Le Parisien Article. Read one Le Parisien story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/leparisien/article}
   */
  public ApiResponse leparisienArticle(LeparisienArticleParams params) {
    return leparisienArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/leparisien/article} with per-request options. */
  public ApiResponse leparisienArticle(LeparisienArticleParams params, RequestOptions options) {
    return call("leparisien_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Le Parisien Search. List Le Parisien stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/leparisien/search}
   */
  public ApiResponse leparisienSearch(LeparisienSearchParams params) {
    return leparisienSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/leparisien/search} with per-request options. */
  public ApiResponse leparisienSearch(LeparisienSearchParams params, RequestOptions options) {
    return call("leparisien_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * L'Équipe Article. Read one L'Équipe story: headline, byline, timestamps, and paragraphs. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/lequipe/article}
   */
  public ApiResponse lequipeArticle(LequipeArticleParams params) {
    return lequipeArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/lequipe/article} with per-request options. */
  public ApiResponse lequipeArticle(LequipeArticleParams params, RequestOptions options) {
    return call("lequipe_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * L'Équipe Search. List L'Équipe stories from the front page, a section URL, or a keyword. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/lequipe/search}
   */
  public ApiResponse lequipeSearch(LequipeSearchParams params) {
    return lequipeSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/lequipe/search} with per-request options. */
  public ApiResponse lequipeSearch(LequipeSearchParams params, RequestOptions options) {
    return call("lequipe_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Leroy Merlin Product. Live Leroy Merlin product detail for France and Romania from a URL or identifier: offers, currency, images, features and store context. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/leroymerlin/product}
   */
  public ApiResponse leroymerlinProduct(LeroymerlinProductParams params) {
    return leroymerlinProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/leroymerlin/product} with per-request options. */
  public ApiResponse leroymerlinProduct(LeroymerlinProductParams params, RequestOptions options) {
    return call("leroymerlin_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Leroy Merlin Search. Live Leroy Merlin search across France and Romania: title, URL, price, currency, brand, seller, rating and pagination. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/leroymerlin/search}
   */
  public ApiResponse leroymerlinSearch(LeroymerlinSearchParams params) {
    return leroymerlinSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/leroymerlin/search} with per-request options. */
  public ApiResponse leroymerlinSearch(LeroymerlinSearchParams params, RequestOptions options) {
    return call("leroymerlin_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Les Echos Article. Read one Les Echos story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/lesechos/article}
   */
  public ApiResponse lesechosArticle(LesechosArticleParams params) {
    return lesechosArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/lesechos/article} with per-request options. */
  public ApiResponse lesechosArticle(LesechosArticleParams params, RequestOptions options) {
    return call("lesechos_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Les Echos Search. List Les Echos stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/lesechos/search}
   */
  public ApiResponse lesechosSearch(LesechosSearchParams params) {
    return lesechosSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/lesechos/search} with per-request options. */
  public ApiResponse lesechosSearch(LesechosSearchParams params, RequestOptions options) {
    return call("lesechos_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * L'Express Article. Read one L'Express story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/lexpress/article}
   */
  public ApiResponse lexpressArticle(LexpressArticleParams params) {
    return lexpressArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/lexpress/article} with per-request options. */
  public ApiResponse lexpressArticle(LexpressArticleParams params, RequestOptions options) {
    return call("lexpress_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * L'Express Search. List L'Express stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/lexpress/search}
   */
  public ApiResponse lexpressSearch(LexpressSearchParams params) {
    return lexpressSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/lexpress/search} with per-request options. */
  public ApiResponse lexpressSearch(LexpressSearchParams params, RequestOptions options) {
    return call("lexpress_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Lidl Product. Lidl Product API: fetch full product page data from a Lidl URL or ERP id. Returns pricing, images, description, availability and category via Nuxt SSR parsing. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/lidl/product}
   */
  public ApiResponse lidlProduct(LidlProductParams params) {
    return lidlProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/lidl/product} with per-request options. */
  public ApiResponse lidlProduct(LidlProductParams params, RequestOptions options) {
    return call("lidl_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Lidl Search. Lidl Search API: search product listings by keyword or URL across Lidl online shops in 27 countries. Parses Nuxt SSR payload from HTML; returns prices, ratings, brand and pagination. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/lidl/search}
   */
  public ApiResponse lidlSearch(LidlSearchParams params) {
    return lidlSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/lidl/search} with per-request options. */
  public ApiResponse lidlSearch(LidlSearchParams params, RequestOptions options) {
    return call("lidl_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * LinkedIn Company Info. LinkedIn Company Info API. Fetch firmographics by LinkedIn slug, URL, company ID, or reverse domain lookup (guideflow.com). Industry, headcount, HQ, posts, and more. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/linkedin/company/info}
   */
  public ApiResponse linkedinCompanyInfo(LinkedinCompanyInfoParams params) {
    return linkedinCompanyInfo(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/linkedin/company/info} with per-request options. */
  public ApiResponse linkedinCompanyInfo(LinkedinCompanyInfoParams params, RequestOptions options) {
    return call("linkedin_company_info", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * LinkedIn Job Count. Obtain real-time job counts on LinkedIn by industry, region, and role for strategic planning. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/linkedin/job/count}
   */
  public ApiResponse linkedinJobCount(LinkedinJobCountParams params) {
    return linkedinJobCount(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/linkedin/job/count} with per-request options. */
  public ApiResponse linkedinJobCount(LinkedinJobCountParams params, RequestOptions options) {
    return call("linkedin_job_count", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * LinkedIn Job Info. Dive into LinkedIn job data and trends for in-depth labor market insights. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/linkedin/job/info}
   */
  public ApiResponse linkedinJobInfo(LinkedinJobInfoParams params) {
    return linkedinJobInfo(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/linkedin/job/info} with per-request options. */
  public ApiResponse linkedinJobInfo(LinkedinJobInfoParams params, RequestOptions options) {
    return call("linkedin_job_info", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * LinkedIn Job Search. Experience advanced job data extraction from LinkedIn, enhancing your recruitment strategy. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/linkedin/job/search}
   */
  public ApiResponse linkedinJobSearch(LinkedinJobSearchParams params) {
    return linkedinJobSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/linkedin/job/search} with per-request options. */
  public ApiResponse linkedinJobSearch(LinkedinJobSearchParams params, RequestOptions options) {
    return call("linkedin_job_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * LinkedIn Job Suggest. Get personalized job suggestions based on keywords or locations to streamline your job search. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/linkedin/job/suggest}
   */
  public ApiResponse linkedinJobSuggest(LinkedinJobSuggestParams params) {
    return linkedinJobSuggest(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/linkedin/job/suggest} with per-request options. */
  public ApiResponse linkedinJobSuggest(LinkedinJobSuggestParams params, RequestOptions options) {
    return call("linkedin_job_suggest", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * LinkedIn Post Info. Simplify LinkedIn post retrieval with our efficient API for enhanced content analysis. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/linkedin/post/info}
   */
  public ApiResponse linkedinPostInfo(LinkedinPostInfoParams params) {
    return linkedinPostInfo(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/linkedin/post/info} with per-request options. */
  public ApiResponse linkedinPostInfo(LinkedinPostInfoParams params, RequestOptions options) {
    return call("linkedin_post_info", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * LinkedIn Product Info. Gain competitive insights with detailed LinkedIn product information for strategic advantage. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/linkedin/product/info}
   */
  public ApiResponse linkedinProductInfo(LinkedinProductInfoParams params) {
    return linkedinProductInfo(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/linkedin/product/info} with per-request options. */
  public ApiResponse linkedinProductInfo(LinkedinProductInfoParams params, RequestOptions options) {
    return call("linkedin_product_info", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * LinkedIn Profile Info. Streamline recruitment and business development by extracting valuable LinkedIn profile insights. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/linkedin/profile/info}
   */
  public ApiResponse linkedinProfileInfo(LinkedinProfileInfoParams params) {
    return linkedinProfileInfo(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/linkedin/profile/info} with per-request options. */
  public ApiResponse linkedinProfileInfo(LinkedinProfileInfoParams params, RequestOptions options) {
    return call("linkedin_profile_info", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * LinkedIn Ad Library Ad. Get one LinkedIn Ad Library creative by URL or id: copy, CTA, payer, impressions, and targeting (200 credits). Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/linkedinadlibrary/ad}
   */
  public ApiResponse linkedinadlibraryAd(LinkedinadlibraryAdParams params) {
    return linkedinadlibraryAd(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/linkedinadlibrary/ad} with per-request options. */
  public ApiResponse linkedinadlibraryAd(LinkedinadlibraryAdParams params, RequestOptions options) {
    return call("linkedinadlibrary_ad", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * LinkedIn Ad Library Search. Search the LinkedIn Ad Library by advertiser, keyword, country, and date. Returns ad cards and pagination (200 credits). Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/linkedinadlibrary/search}
   */
  public ApiResponse linkedinadlibrarySearch(LinkedinadlibrarySearchParams params) {
    return linkedinadlibrarySearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/linkedinadlibrary/search} with per-request options. */
  public ApiResponse linkedinadlibrarySearch(LinkedinadlibrarySearchParams params, RequestOptions options) {
    return call("linkedinadlibrary_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * L'Obs Article. Read one L'Obs story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/lobs/article}
   */
  public ApiResponse lobsArticle(LobsArticleParams params) {
    return lobsArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/lobs/article} with per-request options. */
  public ApiResponse lobsArticle(LobsArticleParams params, RequestOptions options) {
    return call("lobs_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * L'Obs Search. List L'Obs stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/lobs/search}
   */
  public ApiResponse lobsSearch(LobsSearchParams params) {
    return lobsSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/lobs/search} with per-request options. */
  public ApiResponse lobsSearch(LobsSearchParams params, RequestOptions options) {
    return call("lobs_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * LoopNet Property. Read one LoopNet commercial listing from its URL. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/loopnet/property}
   */
  public ApiResponse loopnetProperty(LoopnetPropertyParams params) {
    return loopnetProperty(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/loopnet/property} with per-request options. */
  public ApiResponse loopnetProperty(LoopnetPropertyParams params, RequestOptions options) {
    return call("loopnet_property", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * LoopNet Search. Search LoopNet commercial listings by city or by a results URL. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/loopnet/search}
   */
  public ApiResponse loopnetSearch(LoopnetSearchParams params) {
    return loopnetSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/loopnet/search} with per-request options. */
  public ApiResponse loopnetSearch(LoopnetSearchParams params, RequestOptions options) {
    return call("loopnet_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Macy's Product. Read a Macy's product from its URL or numeric id. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/macys/product}
   */
  public ApiResponse macysProduct(MacysProductParams params) {
    return macysProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/macys/product} with per-request options. */
  public ApiResponse macysProduct(MacysProductParams params, RequestOptions options) {
    return call("macys_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Macy's Search. Search Macy's by keyword or a macys.com URL. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/macys/search}
   */
  public ApiResponse macysSearch(MacysSearchParams params) {
    return macysSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/macys/search} with per-request options. */
  public ApiResponse macysSearch(MacysSearchParams params, RequestOptions options) {
    return call("macys_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Maersk Tracking. Track a Maersk container or BOL: origin, destination, current milestone and full transport-plan events via browser rendering. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/maersk/tracking}
   */
  public ApiResponse maerskTracking(MaerskTrackingParams params) {
    return maerskTracking(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/maersk/tracking} with per-request options. */
  public ApiResponse maerskTracking(MaerskTrackingParams params, RequestOptions options) {
    return call("maersk_tracking", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Mango Product. Fetch a Mango product by URL, including the selling price and sizes in stock. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/mango/product}
   */
  public ApiResponse mangoProduct(MangoProductParams params) {
    return mangoProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/mango/product} with per-request options. */
  public ApiResponse mangoProduct(MangoProductParams params, RequestOptions options) {
    return call("mango_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Mango Search. Search Mango by keyword and return product cards with the current selling price. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/mango/search}
   */
  public ApiResponse mangoSearch(MangoSearchParams params) {
    return mangoSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/mango/search} with per-request options. */
  public ApiResponse mangoSearch(MangoSearchParams params, RequestOptions options) {
    return call("mango_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * ManoMano Product. Read a ManoMano product URL. The body is the product page: brand and seller are objects, and the current price is price.primary_price.amount_with_vat. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/manomano/product}
   */
  public ApiResponse manomanoProduct(ManomanoProductParams params) {
    return manomanoProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/manomano/product} with per-request options. */
  public ApiResponse manomanoProduct(ManomanoProductParams params, RequestOptions options) {
    return call("manomano_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * ManoMano Product Offer. List the other sellers for a ManoMano product id. Each offer adds price and price_display on top of the site offer. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/manomano/product/offer}
   */
  public ApiResponse manomanoProductOffer(ManomanoProductOfferParams params) {
    return manomanoProductOffer(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/manomano/product/offer} with per-request options. */
  public ApiResponse manomanoProductOffer(ManomanoProductOfferParams params, RequestOptions options) {
    return call("manomano_product_offer", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * ManoMano Search. Read a ManoMano category URL or keyword. Each card keeps the site fields and adds prices.main, brand_name, and image_fullpath. pagination.next is a boolean. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/manomano/search}
   */
  public ApiResponse manomanoSearch(ManomanoSearchParams params) {
    return manomanoSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/manomano/search} with per-request options. */
  public ApiResponse manomanoSearch(ManomanoSearchParams params, RequestOptions options) {
    return call("manomano_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Marianne Article. Read one Marianne story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/marianne/article}
   */
  public ApiResponse marianneArticle(MarianneArticleParams params) {
    return marianneArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/marianne/article} with per-request options. */
  public ApiResponse marianneArticle(MarianneArticleParams params, RequestOptions options) {
    return call("marianne_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Marianne Search. List Marianne stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/marianne/search}
   */
  public ApiResponse marianneSearch(MarianneSearchParams params) {
    return marianneSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/marianne/search} with per-request options. */
  public ApiResponse marianneSearch(MarianneSearchParams params, RequestOptions options) {
    return call("marianne_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Marketing Dive Article. Read one Marketing Dive story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/marketingdive/article}
   */
  public ApiResponse marketingdiveArticle(MarketingdiveArticleParams params) {
    return marketingdiveArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/marketingdive/article} with per-request options. */
  public ApiResponse marketingdiveArticle(MarketingdiveArticleParams params, RequestOptions options) {
    return call("marketingdive_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Marketing Dive Search. List Marketing Dive stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/marketingdive/search}
   */
  public ApiResponse marketingdiveSearch(MarketingdiveSearchParams params) {
    return marketingdiveSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/marketingdive/search} with per-request options. */
  public ApiResponse marketingdiveSearch(MarketingdiveSearchParams params, RequestOptions options) {
    return call("marketingdive_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Marktplaats Ad. Fetch one Marktplaats ad as a flat object, with price, location, and the posted date when the page publishes it. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/marktplaats/ad}
   */
  public ApiResponse marktplaatsAd(MarktplaatsAdParams params) {
    return marktplaatsAd(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/marktplaats/ad} with per-request options. */
  public ApiResponse marktplaatsAd(MarktplaatsAdParams params, RequestOptions options) {
    return call("marktplaats_ad", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Marktplaats Search. List Marktplaats classifieds for a keyword or a search URL, with price, location, and the calendar date when the card prints one. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/marktplaats/search}
   */
  public ApiResponse marktplaatsSearch(MarktplaatsSearchParams params) {
    return marktplaatsSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/marktplaats/search} with per-request options. */
  public ApiResponse marktplaatsSearch(MarktplaatsSearchParams params, RequestOptions options) {
    return call("marktplaats_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Mascus Ad. Get full details for a Mascus used equipment listing: specs, price, seller and description. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/mascus/ad}
   */
  public ApiResponse mascusAd(MascusAdParams params) {
    return mascusAd(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/mascus/ad} with per-request options. */
  public ApiResponse mascusAd(MascusAdParams params, RequestOptions options) {
    return call("mascus_ad", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Mascus Search. Search used equipment listings on Mascus from a category URL, with pagination that keeps country and category filters. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/mascus/search}
   */
  public ApiResponse mascusSearch(MascusSearchParams params) {
    return mascusSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/mascus/search} with per-request options. */
  public ApiResponse mascusSearch(MascusSearchParams params, RequestOptions options) {
    return call("mascus_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * MediaMarkt Product. Read one MediaMarkt product by id or product URL, in the region you choose. You get price, currency, EAN, and availability. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/mediamarkt/product}
   */
  public ApiResponse mediamarktProduct(MediamarktProductParams params) {
    return mediamarktProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/mediamarkt/product} with per-request options. */
  public ApiResponse mediamarktProduct(MediamarktProductParams params, RequestOptions options) {
    return call("mediamarkt_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * MediaMarkt Search. Search a MediaMarkt shop by keyword. Set region for Switzerland, Germany, Austria, and the other MediaMarktSaturn countries, then page the results. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/mediamarkt/search}
   */
  public ApiResponse mediamarktSearch(MediamarktSearchParams params) {
    return mediamarktSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/mediamarkt/search} with per-request options. */
  public ApiResponse mediamarktSearch(MediamarktSearchParams params, RequestOptions options) {
    return call("mediamarkt_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Mekonomen Product. One car part from mekonomen.se. query is the full product URL. Prices stay in Swedish kronor. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/mekonomen/product}
   */
  public ApiResponse mekonomenProduct(MekonomenProductParams params) {
    return mekonomenProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/mekonomen/product} with per-request options. */
  public ApiResponse mekonomenProduct(MekonomenProductParams params, RequestOptions options) {
    return call("mekonomen_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Mekonomen Search. Car parts and accessories on mekonomen.se. query is a parts keyword such as oljefilter, or a full results URL. page starts at 1. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/mekonomen/search}
   */
  public ApiResponse mekonomenSearch(MekonomenSearchParams params) {
    return mekonomenSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/mekonomen/search} with per-request options. */
  public ApiResponse mekonomenSearch(MekonomenSearchParams params, RequestOptions options) {
    return call("mekonomen_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Mercari Item. Retrieve one Mercari listing, including title, price, currency, photos, and the storefront region. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/mercari/item}
   */
  public ApiResponse mercariItem(MercariItemParams params) {
    return mercariItem(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/mercari/item} with per-request options. */
  public ApiResponse mercariItem(MercariItemParams params, RequestOptions options) {
    return call("mercari_item", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Mercari Search. Search Mercari listings and return titles, prices, photos, and the next page token. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/mercari/search}
   */
  public ApiResponse mercariSearch(MercariSearchParams params) {
    return mercariSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/mercari/search} with per-request options. */
  public ApiResponse mercariSearch(MercariSearchParams params, RequestOptions options) {
    return call("mercari_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Microlaunch Product. Fetch one Microlaunch launch by URL or slug. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/microlaunch/product}
   */
  public ApiResponse microlaunchProduct(MicrolaunchProductParams params) {
    return microlaunchProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/microlaunch/product} with per-request options. */
  public ApiResponse microlaunchProduct(MicrolaunchProductParams params, RequestOptions options) {
    return call("microlaunch_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Microlaunch Search. Search Microlaunch launches by keyword or by a tag or listing URL. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/microlaunch/search}
   */
  public ApiResponse microlaunchSearch(MicrolaunchSearchParams params) {
    return microlaunchSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/microlaunch/search} with per-request options. */
  public ApiResponse microlaunchSearch(MicrolaunchSearchParams params, RequestOptions options) {
    return call("microlaunch_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Micromania Product. Read one Micromania product from its URL or product id. You get the price, brand, EAN, platform, and stock. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/micromania/product}
   */
  public ApiResponse micromaniaProduct(MicromaniaProductParams params) {
    return micromaniaProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/micromania/product} with per-request options. */
  public ApiResponse micromaniaProduct(MicromaniaProductParams params, RequestOptions options) {
    return call("micromania_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Micromania Search. Search Micromania for a keyword or a Search-Show URL. Each card has the product id, name, brand, EAN, price, and stock. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/micromania/search}
   */
  public ApiResponse micromaniaSearch(MicromaniaSearchParams params) {
    return micromaniaSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/micromania/search} with per-request options. */
  public ApiResponse micromaniaSearch(MicromaniaSearchParams params, RequestOptions options) {
    return call("micromania_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Milanuncios Search. List Milanuncios classifieds for a keyword or a search URL, with price, location, and the published date. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/milanuncios/search}
   */
  public ApiResponse milanunciosSearch(MilanunciosSearchParams params) {
    return milanunciosSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/milanuncios/search} with per-request options. */
  public ApiResponse milanunciosSearch(MilanunciosSearchParams params, RequestOptions options) {
    return call("milanuncios_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Mobile Ad. Mobile Ad API. Fetch full car listing data from a mobile.de ad URL or numeric id. Returns pricing, specs, images and features via webunlocker. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/mobile/ad}
   */
  public ApiResponse mobileAd(MobileAdParams params) {
    return mobileAd(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/mobile/ad} with per-request options. */
  public ApiResponse mobileAd(MobileAdParams params, RequestOptions options) {
    return call("mobile_ad", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Mobile Search. Mobile Search API. Same mobile.de inventory for every locale. locale sets the language label and ad links, not which cars are returned. (300 credits) Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/mobile/search}
   */
  public ApiResponse mobileSearch(MobileSearchParams params) {
    return mobileSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/mobile/search} with per-request options. */
  public ApiResponse mobileSearch(MobileSearchParams params, RequestOptions options) {
    return call("mobile_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Mongabay Article. Read one Mongabay story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/mongabay/article}
   */
  public ApiResponse mongabayArticle(MongabayArticleParams params) {
    return mongabayArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/mongabay/article} with per-request options. */
  public ApiResponse mongabayArticle(MongabayArticleParams params, RequestOptions options) {
    return call("mongabay_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Mongabay Search. List Mongabay stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/mongabay/search}
   */
  public ApiResponse mongabaySearch(MongabaySearchParams params) {
    return mongabaySearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/mongabay/search} with per-request options. */
  public ApiResponse mongabaySearch(MongabaySearchParams params, RequestOptions options) {
    return call("mongabay_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Morele Product. Read one morele.net product page. Flat JSON with PLN price, EAN, specs, and availability. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/morele/product}
   */
  public ApiResponse moreleProduct(MoreleProductParams params) {
    return moreleProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/morele/product} with per-request options. */
  public ApiResponse moreleProduct(MoreleProductParams params, RequestOptions options) {
    return call("morele_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Morele Search. Search morele.net by keyword or search URL. Returns product cards with PLN prices and pagination. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/morele/search}
   */
  public ApiResponse moreleSearch(MoreleSearchParams params) {
    return moreleSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/morele/search} with per-request options. */
  public ApiResponse moreleSearch(MoreleSearchParams params, RequestOptions options) {
    return call("morele_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Mother Jones Article. Read one Mother Jones story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/motherjones/article}
   */
  public ApiResponse motherjonesArticle(MotherjonesArticleParams params) {
    return motherjonesArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/motherjones/article} with per-request options. */
  public ApiResponse motherjonesArticle(MotherjonesArticleParams params, RequestOptions options) {
    return call("motherjones_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Mother Jones Search. List Mother Jones stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/motherjones/search}
   */
  public ApiResponse motherjonesSearch(MotherjonesSearchParams params) {
    return motherjonesSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/motherjones/search} with per-request options. */
  public ApiResponse motherjonesSearch(MotherjonesSearchParams params, RequestOptions options) {
    return call("motherjones_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Motor1 Article. Read one Motor1 story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/motor1/article}
   */
  public ApiResponse motor1Article(Motor1ArticleParams params) {
    return motor1Article(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/motor1/article} with per-request options. */
  public ApiResponse motor1Article(Motor1ArticleParams params, RequestOptions options) {
    return call("motor1_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Motor1 Search. List Motor1 stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/motor1/search}
   */
  public ApiResponse motor1Search(Motor1SearchParams params) {
    return motor1Search(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/motor1/search} with per-request options. */
  public ApiResponse motor1Search(Motor1SearchParams params, RequestOptions options) {
    return call("motor1_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Mr.Bricolage Suggest. Live Mr.Bricolage product suggestions for a search keyword or EAN, including title, URL, image, price and currency. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/mrbricolage/suggest}
   */
  public ApiResponse mrbricolageSuggest(MrbricolageSuggestParams params) {
    return mrbricolageSuggest(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/mrbricolage/suggest} with per-request options. */
  public ApiResponse mrbricolageSuggest(MrbricolageSuggestParams params, RequestOptions options) {
    return call("mrbricolage_suggest", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * MSC Search. Search MSC sailings on the country sites. locale selects the market. An empty query opens that market's search. A full URL must stay on the same host and on /search. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/msc/search}
   */
  public ApiResponse mscSearch(MscSearchParams params) {
    return mscSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/msc/search} with per-request options. */
  public ApiResponse mscSearch(MscSearchParams params, RequestOptions options) {
    return call("msc_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Myntra Product. Read one Myntra product, including selling price, MRP, and the printed discount label. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/myntra/product}
   */
  public ApiResponse myntraProduct(MyntraProductParams params) {
    return myntraProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/myntra/product} with per-request options. */
  public ApiResponse myntraProduct(MyntraProductParams params, RequestOptions options) {
    return call("myntra_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Myntra Search. List Myntra products for a keyword or a search URL, with price and the printed discount label. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/myntra/search}
   */
  public ApiResponse myntraSearch(MyntraSearchParams params) {
    return myntraSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/myntra/search} with per-request options. */
  public ApiResponse myntraSearch(MyntraSearchParams params, RequestOptions options) {
    return call("myntra_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * National Mortgage News Article. Read one National Mortgage News story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/nationalmortgagenews/article}
   */
  public ApiResponse nationalmortgagenewsArticle(NationalmortgagenewsArticleParams params) {
    return nationalmortgagenewsArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/nationalmortgagenews/article} with per-request options. */
  public ApiResponse nationalmortgagenewsArticle(NationalmortgagenewsArticleParams params, RequestOptions options) {
    return call("nationalmortgagenews_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * National Mortgage News Search. List National Mortgage News stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/nationalmortgagenews/search}
   */
  public ApiResponse nationalmortgagenewsSearch(NationalmortgagenewsSearchParams params) {
    return nationalmortgagenewsSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/nationalmortgagenews/search} with per-request options. */
  public ApiResponse nationalmortgagenewsSearch(NationalmortgagenewsSearchParams params, RequestOptions options) {
    return call("nationalmortgagenews_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * NBC News Article. Read one NBC News story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/nbcnews/article}
   */
  public ApiResponse nbcnewsArticle(NbcnewsArticleParams params) {
    return nbcnewsArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/nbcnews/article} with per-request options. */
  public ApiResponse nbcnewsArticle(NbcnewsArticleParams params, RequestOptions options) {
    return call("nbcnews_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * NBC News Search. List NBC News stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/nbcnews/search}
   */
  public ApiResponse nbcnewsSearch(NbcnewsSearchParams params) {
    return nbcnewsSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/nbcnews/search} with per-request options. */
  public ApiResponse nbcnewsSearch(NbcnewsSearchParams params, RequestOptions options) {
    return call("nbcnews_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Newegg Product. Read a Newegg product from an item number, catalog id, or URL. Returns price, specs, images, and seller. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/newegg/product}
   */
  public ApiResponse neweggProduct(NeweggProductParams params) {
    return neweggProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/newegg/product} with per-request options. */
  public ApiResponse neweggProduct(NeweggProductParams params, RequestOptions options) {
    return call("newegg_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Newegg Search. Search Newegg by keyword or search URL. Returns item numbers, dollar prices, stock, and pagination. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/newegg/search}
   */
  public ApiResponse neweggSearch(NeweggSearchParams params) {
    return neweggSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/newegg/search} with per-request options. */
  public ApiResponse neweggSearch(NeweggSearchParams params, RequestOptions options) {
    return call("newegg_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * News24 Article. Read one News24 story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/news24/article}
   */
  public ApiResponse news24Article(News24ArticleParams params) {
    return news24Article(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/news24/article} with per-request options. */
  public ApiResponse news24Article(News24ArticleParams params, RequestOptions options) {
    return call("news24_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * News24 Search. List News24 stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/news24/search}
   */
  public ApiResponse news24Search(News24SearchParams params) {
    return news24Search(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/news24/search} with per-request options. */
  public ApiResponse news24Search(News24SearchParams params, RequestOptions options) {
    return call("news24_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Newsweek Article. Read one Newsweek story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/newsweek/article}
   */
  public ApiResponse newsweekArticle(NewsweekArticleParams params) {
    return newsweekArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/newsweek/article} with per-request options. */
  public ApiResponse newsweekArticle(NewsweekArticleParams params, RequestOptions options) {
    return call("newsweek_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Newsweek Search. List Newsweek stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/newsweek/search}
   */
  public ApiResponse newsweekSearch(NewsweekSearchParams params) {
    return newsweekSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/newsweek/search} with per-request options. */
  public ApiResponse newsweekSearch(NewsweekSearchParams params, RequestOptions options) {
    return call("newsweek_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Nike Product. Read a Nike product page. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/nike/product}
   */
  public ApiResponse nikeProduct(NikeProductParams params) {
    return nikeProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/nike/product} with per-request options. */
  public ApiResponse nikeProduct(NikeProductParams params, RequestOptions options) {
    return call("nike_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * North Data Company. North Data company profile: register, address, financials and history (100 credits). Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/northdata/company}
   */
  public ApiResponse northdataCompany(NorthdataCompanyParams params) {
    return northdataCompany(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/northdata/company} with per-request options. */
  public ApiResponse northdataCompany(NorthdataCompanyParams params, RequestOptions options) {
    return call("northdata_company", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * North Data Search. Search North Data companies and people by name. Returns suggestion cards and pagination (100 credits). Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/northdata/search}
   */
  public ApiResponse northdataSearch(NorthdataSearchParams params) {
    return northdataSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/northdata/search} with per-request options. */
  public ApiResponse northdataSearch(NorthdataSearchParams params, RequestOptions options) {
    return call("northdata_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * NOS Article. Read one NOS story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/nos/article}
   */
  public ApiResponse nosArticle(NosArticleParams params) {
    return nosArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/nos/article} with per-request options. */
  public ApiResponse nosArticle(NosArticleParams params, RequestOptions options) {
    return call("nos_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * NOS Search. List NOS stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/nos/search}
   */
  public ApiResponse nosSearch(NosSearchParams params) {
    return nosSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/nos/search} with per-request options. */
  public ApiResponse nosSearch(NosSearchParams params, RequestOptions options) {
    return call("nos_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Novethic Article. Read one Novethic story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/novethic/article}
   */
  public ApiResponse novethicArticle(NovethicArticleParams params) {
    return novethicArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/novethic/article} with per-request options. */
  public ApiResponse novethicArticle(NovethicArticleParams params, RequestOptions options) {
    return call("novethic_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Novethic Search. List Novethic stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/novethic/search}
   */
  public ApiResponse novethicSearch(NovethicSearchParams params) {
    return novethicSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/novethic/search} with per-request options. */
  public ApiResponse novethicSearch(NovethicSearchParams params, RequestOptions options) {
    return call("novethic_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * NPI Provider. Fetch one NPPES provider or organization by 10-digit NPI or provider-view URL, including addresses and taxonomies. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/npi/provider}
   */
  public ApiResponse npiProvider(NpiProviderParams params) {
    return npiProvider(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/npi/provider} with per-request options. */
  public ApiResponse npiProvider(NpiProviderParams params, RequestOptions options) {
    return call("npi_provider", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * NPI Search. Search the NPPES NPI registry by person name, organization, or 10-digit NPI. With NPI-2, a text query is the organization name. total_results is null, and next is set only when the page is full. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/npi/search}
   */
  public ApiResponse npiSearch(NpiSearchParams params) {
    return npiSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/npi/search} with per-request options. */
  public ApiResponse npiSearch(NpiSearchParams params, RequestOptions options) {
    return call("npi_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * NPR Article. Read one NPR story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/npr/article}
   */
  public ApiResponse nprArticle(NprArticleParams params) {
    return nprArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/npr/article} with per-request options. */
  public ApiResponse nprArticle(NprArticleParams params, RequestOptions options) {
    return call("npr_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * NPR Search. List NPR stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/npr/search}
   */
  public ApiResponse nprSearch(NprSearchParams params) {
    return nprSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/npr/search} with per-request options. */
  public ApiResponse nprSearch(NprSearchParams params, RequestOptions options) {
    return call("npr_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * New York Post Article. Read one New York Post story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/nypost/article}
   */
  public ApiResponse nypostArticle(NypostArticleParams params) {
    return nypostArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/nypost/article} with per-request options. */
  public ApiResponse nypostArticle(NypostArticleParams params, RequestOptions options) {
    return call("nypost_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * New York Post Search. List New York Post stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/nypost/search}
   */
  public ApiResponse nypostSearch(NypostSearchParams params) {
    return nypostSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/nypost/search} with per-request options. */
  public ApiResponse nypostSearch(NypostSearchParams params, RequestOptions options) {
    return call("nypost_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Oceanio Search. Search Ocean.io by domain or company name to find the matching company, similar companies, contacts, and people. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/oceanio/search}
   */
  public ApiResponse oceanioSearch(OceanioSearchParams params) {
    return oceanioSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/oceanio/search} with per-request options. */
  public ApiResponse oceanioSearch(OceanioSearchParams params, RequestOptions options) {
    return call("oceanio_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * OfferUp Search. List OfferUp classifieds for a keyword or a search URL, with price and location. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/offerup/search}
   */
  public ApiResponse offerupSearch(OfferupSearchParams params) {
    return offerupSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/offerup/search} with per-request options. */
  public ApiResponse offerupSearch(OfferupSearchParams params, RequestOptions options) {
    return call("offerup_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * OLX Ad. Read one OLX ad from its URL, including OLX Brazil. You get the price, the location, the seller, the attributes, and the Entrega Fácil and online payment flags. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/olx/ad}
   */
  public ApiResponse olxAd(OlxAdParams params) {
    return olxAd(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/olx/ad} with per-request options. */
  public ApiResponse olxAd(OlxAdParams params, RequestOptions options) {
    return call("olx_ad", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * OLX Search. Search OLX by keyword in Brazil or seven other countries. Set region=br for OLX Brazil in reais, sort by newest, filter by price, Entrega Fácil or online payment. Region defaults to Poland. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/olx/search}
   */
  public ApiResponse olxSearch(OlxSearchParams params) {
    return olxSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/olx/search} with per-request options. */
  public ApiResponse olxSearch(OlxSearchParams params, RequestOptions options) {
    return call("olx_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * OpenHunts Product. Fetch one OpenHunts launch, including tagline, pricing, categories, platforms, and website. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/openhunts/product}
   */
  public ApiResponse openhuntsProduct(OpenhuntsProductParams params) {
    return openhuntsProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/openhunts/product} with per-request options. */
  public ApiResponse openhuntsProduct(OpenhuntsProductParams params, RequestOptions options) {
    return call("openhunts_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * OpenHunts Search. List OpenHunts launches for the current week, a category page, trending, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/openhunts/search}
   */
  public ApiResponse openhuntsSearch(OpenhuntsSearchParams params) {
    return openhuntsSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/openhunts/search} with per-request options. */
  public ApiResponse openhuntsSearch(OpenhuntsSearchParams params, RequestOptions options) {
    return call("openhunts_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Opisto Product. Extract one Opisto used part from its URL or id. Omitting region opens the French page. Pass es or it to open the same id on Spain or Italy. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/opisto/product}
   */
  public ApiResponse opistoProduct(OpistoProductParams params) {
    return opistoProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/opisto/product} with per-request options. */
  public ApiResponse opistoProduct(OpistoProductParams params, RequestOptions options) {
    return call("opisto_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Opisto Search. Search Opisto used auto parts by keyword or search URL. Omitting region uses the French storefront. Pass es or it for Spain or Italy. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/opisto/search}
   */
  public ApiResponse opistoSearch(OpistoSearchParams params) {
    return opistoSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/opisto/search} with per-request options. */
  public ApiResponse opistoSearch(OpistoSearchParams params, RequestOptions options) {
    return call("opisto_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Oscaro Product. Oscaro Product API. Fetch full auto parts product data from an Oscaro product URL. Returns pricing, brand, reference, images and availability via browser rendering and JSON-LD parsing. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/oscaro/product}
   */
  public ApiResponse oscaroProduct(OscaroProductParams params) {
    return oscaroProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/oscaro/product} with per-request options. */
  public ApiResponse oscaroProduct(OscaroProductParams params, RequestOptions options) {
    return call("oscaro_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Oscaro Search. Oscaro Search API. Search auto parts by keyword, search URL or category listing on oscaro.com, oscaro.es and oscaro.pt. Returns prices and pagination via browser rendering. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/oscaro/search}
   */
  public ApiResponse oscaroSearch(OscaroSearchParams params) {
    return oscaroSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/oscaro/search} with per-request options. */
  public ApiResponse oscaroSearch(OscaroSearchParams params, RequestOptions options) {
    return call("oscaro_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Ouest-France Article. Read one Ouest-France story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/ouestfrance/article}
   */
  public ApiResponse ouestfranceArticle(OuestfranceArticleParams params) {
    return ouestfranceArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/ouestfrance/article} with per-request options. */
  public ApiResponse ouestfranceArticle(OuestfranceArticleParams params, RequestOptions options) {
    return call("ouestfrance_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Ouest-France Search. List Ouest-France stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/ouestfrance/search}
   */
  public ApiResponse ouestfranceSearch(OuestfranceSearchParams params) {
    return ouestfranceSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/ouestfrance/search} with per-request options. */
  public ApiResponse ouestfranceSearch(OuestfranceSearchParams params, RequestOptions options) {
    return call("ouestfrance_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Ovoko Ad. Extract an Ovoko or RRR.lt used-part listing from its URL: price, currency, stock status, images, warranty, OEM codes, donor vehicle and seller. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/ovoko/ad}
   */
  public ApiResponse ovokoAd(OvokoAdParams params) {
    return ovokoAd(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/ovoko/ad} with per-request options. */
  public ApiResponse ovokoAd(OvokoAdParams params, RequestOptions options) {
    return call("ovoko_ad", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Ovoko Search. Search Ovoko and RRR.lt used auto parts by OEM number or keywords from a search URL: listing SKU, URL, price, currency, OEM codes, seller, vehicle and pagination. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/ovoko/search}
   */
  public ApiResponse ovokoSearch(OvokoSearchParams params) {
    return ovokoSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/ovoko/search} with per-request options. */
  public ApiResponse ovokoSearch(OvokoSearchParams params, RequestOptions options) {
    return call("ovoko_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Owler Company Info. Retrieve detailed company intelligence from Owler, including revenue, employee count, CEO info, competitors, funding, and industry sectors. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/owler/company/info}
   */
  public ApiResponse owlerCompanyInfo(OwlerCompanyInfoParams params) {
    return owlerCompanyInfo(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/owler/company/info} with per-request options. */
  public ApiResponse owlerCompanyInfo(OwlerCompanyInfoParams params, RequestOptions options) {
    return call("owler_company_info", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Owler Search. Search for companies on Owler by name or keyword, returning a list of matching companies with slugs, logos, domains, and profile URLs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/owler/search}
   */
  public ApiResponse owlerSearch(OwlerSearchParams params) {
    return owlerSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/owler/search} with per-request options. */
  public ApiResponse owlerSearch(OwlerSearchParams params, RequestOptions options) {
    return call("owler_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * PagesJaunes Page Info. Retrieve detailed business information from a PagesJaunes page, including contact details, opening hours, services, payment methods, and SIREN number. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/pagesjaunes/page/info}
   */
  public ApiResponse pagesjaunesPageInfo(PagesjaunesPageInfoParams params) {
    return pagesjaunesPageInfo(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/pagesjaunes/page/info} with per-request options. */
  public ApiResponse pagesjaunesPageInfo(PagesjaunesPageInfoParams params, RequestOptions options) {
    return call("pagesjaunes_page_info", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * PagesJaunes Search. Search PagesJaunes for French local businesses by category and location, returning paginated results with contact details and ratings. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/pagesjaunes/search}
   */
  public ApiResponse pagesjaunesSearch(PagesjaunesSearchParams params) {
    return pagesjaunesSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/pagesjaunes/search} with per-request options. */
  public ApiResponse pagesjaunesSearch(PagesjaunesSearchParams params, RequestOptions options) {
    return call("pagesjaunes_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Patreon Profile Info. Retrieve a Patreon creator profile with patron counts, membership tiers, campaign summary, and creator metadata. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/patreon/profile/info}
   */
  public ApiResponse patreonProfileInfo(PatreonProfileInfoParams params) {
    return patreonProfileInfo(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/patreon/profile/info} with per-request options. */
  public ApiResponse patreonProfileInfo(PatreonProfileInfoParams params, RequestOptions options) {
    return call("patreon_profile_info", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Patreon Search. Search Patreon creators by keyword and retrieve campaign cards with patron counts, post counts, and profile URLs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/patreon/search}
   */
  public ApiResponse patreonSearch(PatreonSearchParams params) {
    return patreonSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/patreon/search} with per-request options. */
  public ApiResponse patreonSearch(PatreonSearchParams params, RequestOptions options) {
    return call("patreon_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * PC Gamer Article. Read one PC Gamer story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/pcgamer/article}
   */
  public ApiResponse pcgamerArticle(PcgamerArticleParams params) {
    return pcgamerArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/pcgamer/article} with per-request options. */
  public ApiResponse pcgamerArticle(PcgamerArticleParams params, RequestOptions options) {
    return call("pcgamer_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * PC Gamer Search. List PC Gamer stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/pcgamer/search}
   */
  public ApiResponse pcgamerSearch(PcgamerSearchParams params) {
    return pcgamerSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/pcgamer/search} with per-request options. */
  public ApiResponse pcgamerSearch(PcgamerSearchParams params, RequestOptions options) {
    return call("pcgamer_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Peerlist Launch. Fetch one Peerlist project from its URL, handle/project/slug, or a slug listed in the current Launchpad week. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/peerlist/launch}
   */
  public ApiResponse peerlistLaunch(PeerlistLaunchParams params) {
    return peerlistLaunch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/peerlist/launch} with per-request options. */
  public ApiResponse peerlistLaunch(PeerlistLaunchParams params, RequestOptions options) {
    return call("peerlist_launch", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Peerlist Search. List Peerlist Launchpad projects from a week URL, a category URL, or a keyword that filters the current week. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/peerlist/search}
   */
  public ApiResponse peerlistSearch(PeerlistSearchParams params) {
    return peerlistSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/peerlist/search} with per-request options. */
  public ApiResponse peerlistSearch(PeerlistSearchParams params, RequestOptions options) {
    return call("peerlist_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * PetSmart Product. Read one PetSmart product URL, including the selected size, dollar price, flavor, and item number. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/petsmart/product}
   */
  public ApiResponse petsmartProduct(PetsmartProductParams params) {
    return petsmartProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/petsmart/product} with per-request options. */
  public ApiResponse petsmartProduct(PetsmartProductParams params, RequestOptions options) {
    return call("petsmart_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * PetSmart Search. Search PetSmart by keyword or search URL. Page through pet food, litter, and supplies with dollar prices. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/petsmart/search}
   */
  public ApiResponse petsmartSearch(PetsmartSearchParams params) {
    return petsmartSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/petsmart/search} with per-request options. */
  public ApiResponse petsmartSearch(PetsmartSearchParams params, RequestOptions options) {
    return call("petsmart_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Picard Product. Picard Product API. Fetch full frozen food product data from a Picard URL or reference. Returns pricing, images, description, Nutri-Score, Planet-Score, breadcrumb and reviews. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/picard/product}
   */
  public ApiResponse picardProduct(PicardProductParams params) {
    return picardProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/picard/product} with per-request options. */
  public ApiResponse picardProduct(PicardProductParams params, RequestOptions options) {
    return call("picard_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Picard Search. Picard Search API. Search frozen food listings on picard.fr by keyword or URL. Parses SFCC Search-UpdateGrid HTML; returns prices, Nutri-Score, ratings and pagination. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/picard/search}
   */
  public ApiResponse picardSearch(PicardSearchParams params) {
    return picardSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/picard/search} with per-request options. */
  public ApiResponse picardSearch(PicardSearchParams params, RequestOptions options) {
    return call("picard_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Pinterest User Info. Access Pinterest user profiles and analytics for targeted marketing and audience insights. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/pinterest/user/info}
   */
  public ApiResponse pinterestUserInfo(PinterestUserInfoParams params) {
    return pinterestUserInfo(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/pinterest/user/info} with per-request options. */
  public ApiResponse pinterestUserInfo(PinterestUserInfoParams params, RequestOptions options) {
    return call("pinterest_user_info", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * PitchBook Company Info. Get a PitchBook company profile: overview, funding, competitors and more via browser rendering. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/pitchbook/company/info}
   */
  public ApiResponse pitchbookCompanyInfo(PitchbookCompanyInfoParams params) {
    return pitchbookCompanyInfo(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/pitchbook/company/info} with per-request options. */
  public ApiResponse pitchbookCompanyInfo(PitchbookCompanyInfoParams params, RequestOptions options) {
    return call("pitchbook_company_info", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * PitchBook Search. Search PitchBook for companies, news and profiles by keyword or search URL via browser rendering. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/pitchbook/search}
   */
  public ApiResponse pitchbookSearch(PitchbookSearchParams params) {
    return pitchbookSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/pitchbook/search} with per-request options. */
  public ApiResponse pitchbookSearch(PitchbookSearchParams params, RequestOptions options) {
    return call("pitchbook_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Point.P Product. Point.P Product API: scrape live /p/ product pages from a full URL. Get title, images, EAN, pricing, specifications, and breadcrumbs as JSON via browser rendering. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/pointp/product}
   */
  public ApiResponse pointpProduct(PointpProductParams params) {
    return pointpProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/pointp/product} with per-request options. */
  public ApiResponse pointpProduct(PointpProductParams params, RequestOptions options) {
    return call("pointp_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Point.P Search. Point.P Search API: search by keyword or URL and get building-material listings with prices, brands, ratings, units, and pagination as JSON via browser rendering. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/pointp/search}
   */
  public ApiResponse pointpSearch(PointpSearchParams params) {
    return pointpSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/pointp/search} with per-request options. */
  public ApiResponse pointpSearch(PointpSearchParams params, RequestOptions options) {
    return call("pointp_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Polygon Article. Read one Polygon story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/polygon/article}
   */
  public ApiResponse polygonArticle(PolygonArticleParams params) {
    return polygonArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/polygon/article} with per-request options. */
  public ApiResponse polygonArticle(PolygonArticleParams params, RequestOptions options) {
    return call("polygon_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Polygon Search. List Polygon stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/polygon/search}
   */
  public ApiResponse polygonSearch(PolygonSearchParams params) {
    return polygonSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/polygon/search} with per-request options. */
  public ApiResponse polygonSearch(PolygonSearchParams params, RequestOptions options) {
    return call("polygon_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Poshmark Product. Get one Poshmark listing from its URL or listing id. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/poshmark/product}
   */
  public ApiResponse poshmarkProduct(PoshmarkProductParams params) {
    return poshmarkProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/poshmark/product} with per-request options. */
  public ApiResponse poshmarkProduct(PoshmarkProductParams params, RequestOptions options) {
    return call("poshmark_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Poshmark Search. List Poshmark listings for a keyword or a search URL. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/poshmark/search}
   */
  public ApiResponse poshmarkSearch(PoshmarkSearchParams params) {
    return poshmarkSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/poshmark/search} with per-request options. */
  public ApiResponse poshmarkSearch(PoshmarkSearchParams params, RequestOptions options) {
    return call("poshmark_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * PR Newswire Article. Read one PR Newswire press release from its URL. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/prnewswire/article}
   */
  public ApiResponse prnewswireArticle(PrnewswireArticleParams params) {
    return prnewswireArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/prnewswire/article} with per-request options. */
  public ApiResponse prnewswireArticle(PrnewswireArticleParams params, RequestOptions options) {
    return call("prnewswire_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * PR Newswire Search. Search PR Newswire press releases by keyword or by a news-search URL. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/prnewswire/search}
   */
  public ApiResponse prnewswireSearch(PrnewswireSearchParams params) {
    return prnewswireSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/prnewswire/search} with per-request options. */
  public ApiResponse prnewswireSearch(PrnewswireSearchParams params, RequestOptions options) {
    return call("prnewswire_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * ProductHunt Product Info. Retrieve product data from ProductHunt, including tagline, categories, screenshots, reviews rating, and social links. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/producthunt/product/info}
   */
  public ApiResponse producthuntProductInfo(ProducthuntProductInfoParams params) {
    return producthuntProductInfo(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/producthunt/product/info} with per-request options. */
  public ApiResponse producthuntProductInfo(ProducthuntProductInfoParams params, RequestOptions options) {
    return call("producthunt_product_info", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * ProPublica Article. Read one ProPublica story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/propublica/article}
   */
  public ApiResponse propublicaArticle(PropublicaArticleParams params) {
    return propublicaArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/propublica/article} with per-request options. */
  public ApiResponse propublicaArticle(PropublicaArticleParams params, RequestOptions options) {
    return call("propublica_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * ProPublica Search. List ProPublica stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/propublica/search}
   */
  public ApiResponse propublicaSearch(PropublicaSearchParams params) {
    return propublicaSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/propublica/search} with per-request options. */
  public ApiResponse propublicaSearch(PropublicaSearchParams params, RequestOptions options) {
    return call("propublica_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Proshop Product. Read one proshop.dk product page. Flat JSON with DKK price, EAN, specs, and stock text. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/proshop/product}
   */
  public ApiResponse proshopProduct(ProshopProductParams params) {
    return proshopProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/proshop/product} with per-request options. */
  public ApiResponse proshopProduct(ProshopProductParams params, RequestOptions options) {
    return call("proshop_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Proshop Search. Search proshop.dk by keyword or search URL. Returns product cards with DKK prices and pagination. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/proshop/search}
   */
  public ApiResponse proshopSearch(ProshopSearchParams params) {
    return proshopSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/proshop/search} with per-request options. */
  public ApiResponse proshopSearch(ProshopSearchParams params, RequestOptions options) {
    return call("proshop_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Puma Product. Read a Puma product from France or the United States. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/puma/product}
   */
  public ApiResponse pumaProduct(PumaProductParams params) {
    return pumaProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/puma/product} with per-request options. */
  public ApiResponse pumaProduct(PumaProductParams params, RequestOptions options) {
    return call("puma_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Puma Search. Search Puma in France or the United States. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/puma/search}
   */
  public ApiResponse pumaSearch(PumaSearchParams params) {
    return pumaSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/puma/search} with per-request options. */
  public ApiResponse pumaSearch(PumaSearchParams params, RequestOptions options) {
    return call("puma_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Quoka Ad. Read one Quoka ad, including its price, location, date, description, images, and seller. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/quoka/ad}
   */
  public ApiResponse quokaAd(QuokaAdParams params) {
    return quokaAd(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/quoka/ad} with per-request options. */
  public ApiResponse quokaAd(QuokaAdParams params, RequestOptions options) {
    return call("quoka_ad", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Quoka Search. List Quoka classifieds for a keyword or a search URL, with price, location, and the date the card shows. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/quoka/search}
   */
  public ApiResponse quokaSearch(QuokaSearchParams params) {
    return quokaSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/quoka/search} with per-request options. */
  public ApiResponse quokaSearch(QuokaSearchParams params, RequestOptions options) {
    return call("quoka_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Rappi Product. Fetch one Rappi Mexico product, including the primary store price and the other store offers. The primary price can differ from a search card. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/rappi/product}
   */
  public ApiResponse rappiProduct(RappiProductParams params) {
    return rappiProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/rappi/product} with per-request options. */
  public ApiResponse rappiProduct(RappiProductParams params, RequestOptions options) {
    return call("rappi_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Rappi Search. Search Rappi Mexico on rappi.com.mx. The city resolves to Mexico City. Each row is one store offer, and next is null. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/rappi/search}
   */
  public ApiResponse rappiSearch(RappiSearchParams params) {
    return rappiSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/rappi/search} with per-request options. */
  public ApiResponse rappiSearch(RappiSearchParams params, RequestOptions options) {
    return call("rappi_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Rate My Professors Professor. Read one Rate My Professors profile, including difficulty and would-take-again when the page shows them. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/ratemyprofessors/professor}
   */
  public ApiResponse ratemyprofessorsProfessor(RatemyprofessorsProfessorParams params) {
    return ratemyprofessorsProfessor(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/ratemyprofessors/professor} with per-request options. */
  public ApiResponse ratemyprofessorsProfessor(RatemyprofessorsProfessorParams params, RequestOptions options) {
    return call("ratemyprofessors_professor", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Rate My Professors Search. Search Rate My Professors by name. Cards include school, department, difficulty, and would-take-again when the card shows them. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/ratemyprofessors/search}
   */
  public ApiResponse ratemyprofessorsSearch(RatemyprofessorsSearchParams params) {
    return ratemyprofessorsSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/ratemyprofessors/search} with per-request options. */
  public ApiResponse ratemyprofessorsSearch(RatemyprofessorsSearchParams params, RequestOptions options) {
    return call("ratemyprofessors_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * realestate.com.au Search. Search realestate.com.au buy, rent, or sold results. A place such as Sydney, NSW defaults to homes for sale. Each card has price, address, rooms, and a property URL. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/realestatecomau/search}
   */
  public ApiResponse realestatecomauSearch(RealestatecomauSearchParams params) {
    return realestatecomauSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/realestatecomau/search} with per-request options. */
  public ApiResponse realestatecomauSearch(RealestatecomauSearchParams params, RequestOptions options) {
    return call("realestatecomau_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Realtor Property. Extract full property details from a Realtor.com listing URL, including price, specs, photos, agents, features, and location data. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/realtor/property}
   */
  public ApiResponse realtorProperty(RealtorPropertyParams params) {
    return realtorProperty(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/realtor/property} with per-request options. */
  public ApiResponse realtorProperty(RealtorPropertyParams params, RequestOptions options) {
    return call("realtor_property", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Realtor Search. Search Realtor.com listings from a search URL and retrieve prices, beds, baths, sqft, photos, and property metadata. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/realtor/search}
   */
  public ApiResponse realtorSearch(RealtorSearchParams params) {
    return realtorSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/realtor/search} with per-request options. */
  public ApiResponse realtorSearch(RealtorSearchParams params, RequestOptions options) {
    return call("realtor_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Redfin Property. Read one for-sale Redfin home. Pass the url from search, which already includes the market id. The response is a flat listing, the same fields as one search result. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/redfin/property}
   */
  public ApiResponse redfinProperty(RedfinPropertyParams params) {
    return redfinProperty(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/redfin/property} with per-request options. */
  public ApiResponse redfinProperty(RedfinPropertyParams params, RequestOptions options) {
    return call("redfin_property", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Redfin Search. Search for-sale homes on Redfin from a city, neighborhood, or county link. Each listing url includes the market id to pass to the property endpoint. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/redfin/search}
   */
  public ApiResponse redfinSearch(RedfinSearchParams params) {
    return redfinSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/redfin/search} with per-request options. */
  public ApiResponse redfinSearch(RedfinSearchParams params, RequestOptions options) {
    return call("redfin_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Reichelt Product. Read one reichelt.de product URL, including article number, EAN, and the euro price. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/reichelt/product}
   */
  public ApiResponse reicheltProduct(ReicheltProductParams params) {
    return reicheltProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/reichelt/product} with per-request options. */
  public ApiResponse reicheltProduct(ReicheltProductParams params, RequestOptions options) {
    return call("reichelt_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Reichelt Search. Search reichelt.de by keyword or category. Euro prices are rebuilt from the number, including whole-euro amounts. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/reichelt/search}
   */
  public ApiResponse reicheltSearch(ReicheltSearchParams params) {
    return reicheltSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/reichelt/search} with per-request options. */
  public ApiResponse reicheltSearch(ReicheltSearchParams params, RequestOptions options) {
    return call("reichelt_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Reporterre Article. Read one Reporterre story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/reporterre/article}
   */
  public ApiResponse reporterreArticle(ReporterreArticleParams params) {
    return reporterreArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/reporterre/article} with per-request options. */
  public ApiResponse reporterreArticle(ReporterreArticleParams params, RequestOptions options) {
    return call("reporterre_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Reporterre Search. List Reporterre stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/reporterre/search}
   */
  public ApiResponse reporterreSearch(ReporterreSearchParams params) {
    return reporterreSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/reporterre/search} with per-request options. */
  public ApiResponse reporterreSearch(ReporterreSearchParams params, RequestOptions options) {
    return call("reporterre_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * la Repubblica Article. Read one la Repubblica story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/repubblica/article}
   */
  public ApiResponse repubblicaArticle(RepubblicaArticleParams params) {
    return repubblicaArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/repubblica/article} with per-request options. */
  public ApiResponse repubblicaArticle(RepubblicaArticleParams params, RequestOptions options) {
    return call("repubblica_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * la Repubblica Search. List la Repubblica stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/repubblica/search}
   */
  public ApiResponse repubblicaSearch(RepubblicaSearchParams params) {
    return repubblicaSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/repubblica/search} with per-request options. */
  public ApiResponse repubblicaSearch(RepubblicaSearchParams params, RequestOptions options) {
    return call("repubblica_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Responsible Statecraft Article. Read one Responsible Statecraft story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/responsiblestatecraft/article}
   */
  public ApiResponse responsiblestatecraftArticle(ResponsiblestatecraftArticleParams params) {
    return responsiblestatecraftArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/responsiblestatecraft/article} with per-request options. */
  public ApiResponse responsiblestatecraftArticle(ResponsiblestatecraftArticleParams params, RequestOptions options) {
    return call("responsiblestatecraft_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Responsible Statecraft Search. List Responsible Statecraft stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/responsiblestatecraft/search}
   */
  public ApiResponse responsiblestatecraftSearch(ResponsiblestatecraftSearchParams params) {
    return responsiblestatecraftSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/responsiblestatecraft/search} with per-request options. */
  public ApiResponse responsiblestatecraftSearch(ResponsiblestatecraftSearchParams params, RequestOptions options) {
    return call("responsiblestatecraft_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Restaurant Dive Article. Read one Restaurant Dive story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/restaurantdive/article}
   */
  public ApiResponse restaurantdiveArticle(RestaurantdiveArticleParams params) {
    return restaurantdiveArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/restaurantdive/article} with per-request options. */
  public ApiResponse restaurantdiveArticle(RestaurantdiveArticleParams params, RequestOptions options) {
    return call("restaurantdive_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Restaurant Dive Search. List Restaurant Dive stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/restaurantdive/search}
   */
  public ApiResponse restaurantdiveSearch(RestaurantdiveSearchParams params) {
    return restaurantdiveSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/restaurantdive/search} with per-request options. */
  public ApiResponse restaurantdiveSearch(RestaurantdiveSearchParams params, RequestOptions options) {
    return call("restaurantdive_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Retail Dive Article. Read one Retail Dive story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/retaildive/article}
   */
  public ApiResponse retaildiveArticle(RetaildiveArticleParams params) {
    return retaildiveArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/retaildive/article} with per-request options. */
  public ApiResponse retaildiveArticle(RetaildiveArticleParams params, RequestOptions options) {
    return call("retaildive_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Retail Dive Search. List Retail Dive stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/retaildive/search}
   */
  public ApiResponse retaildiveSearch(RetaildiveSearchParams params) {
    return retaildiveSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/retaildive/search} with per-request options. */
  public ApiResponse retaildiveSearch(RetaildiveSearchParams params, RequestOptions options) {
    return call("retaildive_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Reuters Article. Fetch one Reuters story, with the headline, dates, author, and paragraphs. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/reuters/article}
   */
  public ApiResponse reutersArticle(ReutersArticleParams params) {
    return reutersArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/reuters/article} with per-request options. */
  public ApiResponse reutersArticle(ReutersArticleParams params, RequestOptions options) {
    return call("reuters_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Reuters Search. List Reuters stories for a keyword or a site-search URL, with the section and the time on the card. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/reuters/search}
   */
  public ApiResponse reutersSearch(ReutersSearchParams params) {
    return reutersSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/reuters/search} with per-request options. */
  public ApiResponse reutersSearch(ReutersSearchParams params, RequestOptions options) {
    return call("reuters_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Reverb Product. Reverb Product API: fetch full listing data from a Reverb URL or listing id. Returns pricing, specs, images, description and shop info via browser rendering. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/reverb/product}
   */
  public ApiResponse reverbProduct(ReverbProductParams params) {
    return reverbProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/reverb/product} with per-request options. */
  public ApiResponse reverbProduct(ReverbProductParams params, RequestOptions options) {
    return call("reverb_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Reverb Search. Reverb Search API: search music gear listings by keyword, query string or marketplace URL on Reverb. Returns prices, thumbnails and pagination via browser rendering. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/reverb/search}
   */
  public ApiResponse reverbSearch(ReverbSearchParams params) {
    return reverbSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/reverb/search} with per-request options. */
  public ApiResponse reverbSearch(ReverbSearchParams params, RequestOptions options) {
    return call("reverb_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Rexel Product. Get a Rexel France product page: references, EAN, descriptions, images and specs via browser rendering. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/rexel/product}
   */
  public ApiResponse rexelProduct(RexelProductParams params) {
    return rexelProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/rexel/product} with per-request options. */
  public ApiResponse rexelProduct(RexelProductParams params, RequestOptions options) {
    return call("rexel_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Rexel Search. Search Rexel France by keyword, EAN or search URL. Returns product cards and pagination. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/rexel/search}
   */
  public ApiResponse rexelSearch(RexelSearchParams params) {
    return rexelSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/rexel/search} with per-request options. */
  public ApiResponse rexelSearch(RexelSearchParams params, RequestOptions options) {
    return call("rexel_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * RFI Article. Read one RFI story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/rfi/article}
   */
  public ApiResponse rfiArticle(RfiArticleParams params) {
    return rfiArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/rfi/article} with per-request options. */
  public ApiResponse rfiArticle(RfiArticleParams params, RequestOptions options) {
    return call("rfi_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * RFI Search. List RFI stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/rfi/search}
   */
  public ApiResponse rfiSearch(RfiSearchParams params) {
    return rfiSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/rfi/search} with per-request options. */
  public ApiResponse rfiSearch(RfiSearchParams params, RequestOptions options) {
    return call("rfi_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Rightmove Property. Read one Rightmove property from its URL or numeric id. The response is a flat object with price, tenure, floor area, stations, and the agent. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/rightmove/property}
   */
  public ApiResponse rightmoveProperty(RightmovePropertyParams params) {
    return rightmoveProperty(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/rightmove/property} with per-request options. */
  public ApiResponse rightmoveProperty(RightmovePropertyParams params, RequestOptions options) {
    return call("rightmove_property", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Rightmove Search. Search Rightmove by a UK place name or a search URL. Each card has a numeric price, a price label rebuilt from that number, the address, the agent, and a property URL. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/rightmove/search}
   */
  public ApiResponse rightmoveSearch(RightmoveSearchParams params) {
    return rightmoveSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/rightmove/search} with per-request options. */
  public ApiResponse rightmoveSearch(RightmoveSearchParams params, RequestOptions options) {
    return call("rightmove_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Rock Paper Shotgun Article. Read one Rock Paper Shotgun story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/rockpapershotgun/article}
   */
  public ApiResponse rockpapershotgunArticle(RockpapershotgunArticleParams params) {
    return rockpapershotgunArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/rockpapershotgun/article} with per-request options. */
  public ApiResponse rockpapershotgunArticle(RockpapershotgunArticleParams params, RequestOptions options) {
    return call("rockpapershotgun_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Rock Paper Shotgun Search. List Rock Paper Shotgun stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/rockpapershotgun/search}
   */
  public ApiResponse rockpapershotgunSearch(RockpapershotgunSearchParams params) {
    return rockpapershotgunSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/rockpapershotgun/search} with per-request options. */
  public ApiResponse rockpapershotgunSearch(RockpapershotgunSearchParams params, RequestOptions options) {
    return call("rockpapershotgun_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Royal Caribbean Search. Search Royal Caribbean cruises in a country market and return itinerary cards with the average price per person. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/royalcaribbean/search}
   */
  public ApiResponse royalcaribbeanSearch(RoyalcaribbeanSearchParams params) {
    return royalcaribbeanSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/royalcaribbean/search} with per-request options. */
  public ApiResponse royalcaribbeanSearch(RoyalcaribbeanSearchParams params, RequestOptions options) {
    return call("royalcaribbean_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * RS Online Product. Read one RS Online UK product URL, including the RS stock number, manufacturer part, and pound price. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/rsonline/product}
   */
  public ApiResponse rsonlineProduct(RsonlineProductParams params) {
    return rsonlineProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/rsonline/product} with per-request options. */
  public ApiResponse rsonlineProduct(RsonlineProductParams params, RequestOptions options) {
    return call("rsonline_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * RS Online Search. Search RS Online UK by keyword or category. Pound prices keep the amount printed on the page. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/rsonline/search}
   */
  public ApiResponse rsonlineSearch(RsonlineSearchParams params) {
    return rsonlineSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/rsonline/search} with per-request options. */
  public ApiResponse rsonlineSearch(RsonlineSearchParams params, RequestOptions options) {
    return call("rsonline_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * RTBF Article. Read one RTBF story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/rtbf/article}
   */
  public ApiResponse rtbfArticle(RtbfArticleParams params) {
    return rtbfArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/rtbf/article} with per-request options. */
  public ApiResponse rtbfArticle(RtbfArticleParams params, RequestOptions options) {
    return call("rtbf_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * RTBF Search. List RTBF stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/rtbf/search}
   */
  public ApiResponse rtbfSearch(RtbfSearchParams params) {
    return rtbfSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/rtbf/search} with per-request options. */
  public ApiResponse rtbfSearch(RtbfSearchParams params, RequestOptions options) {
    return call("rtbf_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * RTS Article. Read one RTS story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/rts/article}
   */
  public ApiResponse rtsArticle(RtsArticleParams params) {
    return rtsArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/rts/article} with per-request options. */
  public ApiResponse rtsArticle(RtsArticleParams params, RequestOptions options) {
    return call("rts_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * RTS Search. List RTS stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/rts/search}
   */
  public ApiResponse rtsSearch(RtsSearchParams params) {
    return rtsSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/rts/search} with per-request options. */
  public ApiResponse rtsSearch(RtsSearchParams params, RequestOptions options) {
    return call("rts_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * RUSI Article. Read one RUSI story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/rusi/article}
   */
  public ApiResponse rusiArticle(RusiArticleParams params) {
    return rusiArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/rusi/article} with per-request options. */
  public ApiResponse rusiArticle(RusiArticleParams params, RequestOptions options) {
    return call("rusi_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * RUSI Search. List RUSI stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/rusi/search}
   */
  public ApiResponse rusiSearch(RusiSearchParams params) {
    return rusiSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/rusi/search} with per-request options. */
  public ApiResponse rusiSearch(RusiSearchParams params, RequestOptions options) {
    return call("rusi_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * SaaSHub Alternatives. List the alternatives SaaSHub shows for a product. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/saashub/alternatives}
   */
  public ApiResponse saashubAlternatives(SaashubAlternativesParams params) {
    return saashubAlternatives(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/saashub/alternatives} with per-request options. */
  public ApiResponse saashubAlternatives(SaashubAlternativesParams params, RequestOptions options) {
    return call("saashub_alternatives", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * SaaSHub Product. Read one SaaSHub product, including its tagline, categories, features, and screenshots. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/saashub/product}
   */
  public ApiResponse saashubProduct(SaashubProductParams params) {
    return saashubProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/saashub/product} with per-request options. */
  public ApiResponse saashubProduct(SaashubProductParams params, RequestOptions options) {
    return call("saashub_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * SaaSHub Search. Search SaaSHub software by keyword, slug, or product URL. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/saashub/search}
   */
  public ApiResponse saashubSearch(SaashubSearchParams params) {
    return saashubSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/saashub/search} with per-request options. */
  public ApiResponse saashubSearch(SaashubSearchParams params, RequestOptions options) {
    return call("saashub_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * South China Morning Post Article. Read one South China Morning Post story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/scmp/article}
   */
  public ApiResponse scmpArticle(ScmpArticleParams params) {
    return scmpArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/scmp/article} with per-request options. */
  public ApiResponse scmpArticle(ScmpArticleParams params, RequestOptions options) {
    return call("scmp_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * South China Morning Post Search. List South China Morning Post stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/scmp/search}
   */
  public ApiResponse scmpSearch(ScmpSearchParams params) {
    return scmpSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/scmp/search} with per-request options. */
  public ApiResponse scmpSearch(ScmpSearchParams params, RequestOptions options) {
    return call("scmp_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * SCOTUSblog Article. Read one SCOTUSblog story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/scotusblog/article}
   */
  public ApiResponse scotusblogArticle(ScotusblogArticleParams params) {
    return scotusblogArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/scotusblog/article} with per-request options. */
  public ApiResponse scotusblogArticle(ScotusblogArticleParams params, RequestOptions options) {
    return call("scotusblog_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * SCOTUSblog Search. List SCOTUSblog stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/scotusblog/search}
   */
  public ApiResponse scotusblogSearch(ScotusblogSearchParams params) {
    return scotusblogSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/scotusblog/search} with per-request options. */
  public ApiResponse scotusblogSearch(ScotusblogSearchParams params, RequestOptions options) {
    return call("scotusblog_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * SecurityWeek Article. Read one SecurityWeek story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/securityweek/article}
   */
  public ApiResponse securityweekArticle(SecurityweekArticleParams params) {
    return securityweekArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/securityweek/article} with per-request options. */
  public ApiResponse securityweekArticle(SecurityweekArticleParams params, RequestOptions options) {
    return call("securityweek_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * SecurityWeek Search. List SecurityWeek stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/securityweek/search}
   */
  public ApiResponse securityweekSearch(SecurityweekSearchParams params) {
    return securityweekSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/securityweek/search} with per-request options. */
  public ApiResponse securityweekSearch(SecurityweekSearchParams params, RequestOptions options) {
    return call("securityweek_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * SEEK Job. Read one SEEK Australia job from its URL or numeric id. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/seek/job}
   */
  public ApiResponse seekJob(SeekJobParams params) {
    return seekJob(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/seek/job} with per-request options. */
  public ApiResponse seekJob(SeekJobParams params, RequestOptions options) {
    return call("seek_job", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * SEEK Search. Search SEEK Australia jobs by keyword or by a results URL. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/seek/search}
   */
  public ApiResponse seekSearch(SeekSearchParams params) {
    return seekSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/seek/search} with per-request options. */
  public ApiResponse seekSearch(SeekSearchParams params, RequestOptions options) {
    return call("seek_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Seeking Alpha Article. Read one Seeking Alpha story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/seekingalpha/article}
   */
  public ApiResponse seekingalphaArticle(SeekingalphaArticleParams params) {
    return seekingalphaArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/seekingalpha/article} with per-request options. */
  public ApiResponse seekingalphaArticle(SeekingalphaArticleParams params, RequestOptions options) {
    return call("seekingalpha_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Seeking Alpha Search. List Seeking Alpha stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/seekingalpha/search}
   */
  public ApiResponse seekingalphaSearch(SeekingalphaSearchParams params) {
    return seekingalphaSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/seekingalpha/search} with per-request options. */
  public ApiResponse seekingalphaSearch(SeekingalphaSearchParams params, RequestOptions options) {
    return call("seekingalpha_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * SeLoger Agency. Retrieve detailed profile information for a SeLoger real estate agency including contact details, ratings, reviews, and address. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/seloger/agency}
   */
  public ApiResponse selogerAgency(SelogerAgencyParams params) {
    return selogerAgency(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/seloger/agency} with per-request options. */
  public ApiResponse selogerAgency(SelogerAgencyParams params, RequestOptions options) {
    return call("seloger_agency", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * SeLoger Agency Rent. Retrieve paginated rental listings published by a SeLoger agency from its agency ID, profile URL or legacy numeric ID. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/seloger/agency/rent}
   */
  public ApiResponse selogerAgencyRent(SelogerAgencyRentParams params) {
    return selogerAgencyRent(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/seloger/agency/rent} with per-request options. */
  public ApiResponse selogerAgencyRent(SelogerAgencyRentParams params, RequestOptions options) {
    return call("seloger_agency_rent", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * SeLoger Agency Sale. Retrieve paginated for-sale listings published by a SeLoger agency from its agency ID, profile URL or legacy numeric ID. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/seloger/agency/sale}
   */
  public ApiResponse selogerAgencySale(SelogerAgencySaleParams params) {
    return selogerAgencySale(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/seloger/agency/sale} with per-request options. */
  public ApiResponse selogerAgencySale(SelogerAgencySaleParams params, RequestOptions options) {
    return call("seloger_agency_sale", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * SeLoger Property. Efficiently extract detailed data from a SeLoger real estate listing including agency info, pricing, photos, description, and property criteria. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/seloger/property}
   */
  public ApiResponse selogerProperty(SelogerPropertyParams params) {
    return selogerProperty(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/seloger/property} with per-request options. */
  public ApiResponse selogerProperty(SelogerPropertyParams params, RequestOptions options) {
    return call("seloger_property", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * SeLoger Search. Efficiently extract real estate listings from SeLoger search pages for market insights, property management, and investment analysis. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/seloger/search}
   */
  public ApiResponse selogerSearch(SelogerSearchParams params) {
    return selogerSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/seloger/search} with per-request options. */
  public ApiResponse selogerSearch(SelogerSearchParams params, RequestOptions options) {
    return call("seloger_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Sephora Product. Read one European Sephora product by id or product URL. Set region when you are not on the French shop. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/sephora/product}
   */
  public ApiResponse sephoraProduct(SephoraProductParams params) {
    return sephoraProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/sephora/product} with per-request options. */
  public ApiResponse sephoraProduct(SephoraProductParams params, RequestOptions options) {
    return call("sephora_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Sephora Search. Search a European Sephora shop by keyword. Region defaults to France. Page through makeup and skincare cards. The US site is a different page and is not included. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/sephora/search}
   */
  public ApiResponse sephoraSearch(SephoraSearchParams params) {
    return sephoraSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/sephora/search} with per-request options. */
  public ApiResponse sephoraSearch(SephoraSearchParams params, RequestOptions options) {
    return call("sephora_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * SHEIN Product. Retrieve one SHEIN product, including price, images, sizes, and recent reviews. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/shein/product}
   */
  public ApiResponse sheinProduct(SheinProductParams params) {
    return sheinProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/shein/product} with per-request options. */
  public ApiResponse sheinProduct(SheinProductParams params, RequestOptions options) {
    return call("shein_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * SHEIN Search. List SHEIN products for a keyword or a search URL. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/shein/search}
   */
  public ApiResponse sheinSearch(SheinSearchParams params) {
    return sheinSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/shein/search} with per-request options. */
  public ApiResponse sheinSearch(SheinSearchParams params, RequestOptions options) {
    return call("shein_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Shophouzz Product. Retrieve full product details from Shophouzz, including title, price, variants, images, vendor, and structured metadata. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/shophouzz/product}
   */
  public ApiResponse shophouzzProduct(ShophouzzProductParams params) {
    return shophouzzProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/shophouzz/product} with per-request options. */
  public ApiResponse shophouzzProduct(ShophouzzProductParams params, RequestOptions options) {
    return call("shophouzz_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Shopify Apps. Retrieve structured details about any Shopify App Store listing, including title, logo, screenshots, pricing plans, categories, and description. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/shopify/apps}
   */
  public ApiResponse shopifyApps(ShopifyAppsParams params) {
    return shopifyApps(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/shopify/apps} with per-request options. */
  public ApiResponse shopifyApps(ShopifyAppsParams params, RequestOptions options) {
    return call("shopify_apps", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Shopify Catalog. List products from a Shopify shop. query is the shop domain or a URL on that shop. page and limit choose the slice. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/shopify/catalog}
   */
  public ApiResponse shopifyCatalog(ShopifyCatalogParams params) {
    return shopifyCatalog(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/shopify/catalog} with per-request options. */
  public ApiResponse shopifyCatalog(ShopifyCatalogParams params, RequestOptions options) {
    return call("shopify_catalog", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Shopify Collections. List collections from a Shopify shop. query is the shop domain or a URL on that shop. page and limit choose the slice. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/shopify/collections}
   */
  public ApiResponse shopifyCollections(ShopifyCollectionsParams params) {
    return shopifyCollections(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/shopify/collections} with per-request options. */
  public ApiResponse shopifyCollections(ShopifyCollectionsParams params, RequestOptions options) {
    return call("shopify_collections", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Shopify Product. Extract full product details from any Shopify store product page, including title, variants, pricing, images, inventory, and options. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/shopify/product}
   */
  public ApiResponse shopifyProduct(ShopifyProductParams params) {
    return shopifyProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/shopify/product} with per-request options. */
  public ApiResponse shopifyProduct(ShopifyProductParams params, RequestOptions options) {
    return call("shopify_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Sports Illustrated Article. Read one Sports Illustrated story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/si/article}
   */
  public ApiResponse siArticle(SiArticleParams params) {
    return siArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/si/article} with per-request options. */
  public ApiResponse siArticle(SiArticleParams params, RequestOptions options) {
    return call("si_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Sports Illustrated Search. List Sports Illustrated stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/si/search}
   */
  public ApiResponse siSearch(SiSearchParams params) {
    return siSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/si/search} with per-request options. */
  public ApiResponse siSearch(SiSearchParams params, RequestOptions options) {
    return call("si_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * SimilarWeb Domain. Retrieve website traffic and engagement metrics for a domain from the public Similarweb page, including visits, bounce rate, rank, keywords, and traffic sources. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/similarweb/domain}
   */
  public ApiResponse similarwebDomain(SimilarwebDomainParams params) {
    return similarwebDomain(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/similarweb/domain} with per-request options. */
  public ApiResponse similarwebDomain(SimilarwebDomainParams params, RequestOptions options) {
    return call("similarweb_domain", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Similarweb Search. Search the public Similarweb page for websites, companies, and mobile apps related to a keyword. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/similarweb/search}
   */
  public ApiResponse similarwebSearch(SimilarwebSearchParams params) {
    return similarwebSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/similarweb/search} with per-request options. */
  public ApiResponse similarwebSearch(SimilarwebSearchParams params, RequestOptions options) {
    return call("similarweb_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Skruvat Product. One Skruvat product. query is the product URL, or a path when region is se, no, dk, or fi. The object is flat and uses the same fields as a search result. Prices stay in the shop currency. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/skruvat/product}
   */
  public ApiResponse skruvatProduct(SkruvatProductParams params) {
    return skruvatProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/skruvat/product} with per-request options. */
  public ApiResponse skruvatProduct(SkruvatProductParams params, RequestOptions options) {
    return call("skruvat_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Skruvat Search. Car parts search on Skruvat. query is a keyword such as oljefilter, or a search URL. region is se, no, dk, or fi. page starts at 1. Prices stay in the shop currency. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/skruvat/search}
   */
  public ApiResponse skruvatSearch(SkruvatSearchParams params) {
    return skruvatSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/skruvat/search} with per-request options. */
  public ApiResponse skruvatSearch(SkruvatSearchParams params, RequestOptions options) {
    return call("skruvat_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Slate Article. Read one Slate story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/slate/article}
   */
  public ApiResponse slateArticle(SlateArticleParams params) {
    return slateArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/slate/article} with per-request options. */
  public ApiResponse slateArticle(SlateArticleParams params, RequestOptions options) {
    return call("slate_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Slate Search. List Slate stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/slate/search}
   */
  public ApiResponse slateSearch(SlateSearchParams params) {
    return slateSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/slate/search} with per-request options. */
  public ApiResponse slateSearch(SlateSearchParams params, RequestOptions options) {
    return call("slate_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Sydney Morning Herald Article. Read one Sydney Morning Herald story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/smh/article}
   */
  public ApiResponse smhArticle(SmhArticleParams params) {
    return smhArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/smh/article} with per-request options. */
  public ApiResponse smhArticle(SmhArticleParams params, RequestOptions options) {
    return call("smh_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Sydney Morning Herald Search. List Sydney Morning Herald stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/smh/search}
   */
  public ApiResponse smhSearch(SmhSearchParams params) {
    return smhSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/smh/search} with per-request options. */
  public ApiResponse smhSearch(SmhSearchParams params, RequestOptions options) {
    return call("smh_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * SnapEDA Product. SnapEDA Product API: fetch full part page data from a SnapEDA URL or MPN/manufacturer slug. Returns CAD models, datasheet, RoHS, distributor pricing and availability via browser rendering. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/snapeda/product}
   */
  public ApiResponse snapedaProduct(SnapedaProductParams params) {
    return snapedaProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/snapeda/product} with per-request options. */
  public ApiResponse snapedaProduct(SnapedaProductParams params, RequestOptions options) {
    return call("snapeda_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * SnapEDA Search. SnapEDA Search API: search electronic parts by keyword or URL on SnapMagic Search (ex-SnapEDA). Returns MPN, manufacturer, pricing, CAD availability and pagination. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/snapeda/search}
   */
  public ApiResponse snapedaSearch(SnapedaSearchParams params) {
    return snapedaSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/snapeda/search} with per-request options. */
  public ApiResponse snapedaSearch(SnapedaSearchParams params, RequestOptions options) {
    return call("snapeda_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Der Spiegel Article. Read one Der Spiegel story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/spiegel/article}
   */
  public ApiResponse spiegelArticle(SpiegelArticleParams params) {
    return spiegelArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/spiegel/article} with per-request options. */
  public ApiResponse spiegelArticle(SpiegelArticleParams params, RequestOptions options) {
    return call("spiegel_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Der Spiegel Search. List Der Spiegel stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/spiegel/search}
   */
  public ApiResponse spiegelSearch(SpiegelSearchParams params) {
    return spiegelSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/spiegel/search} with per-request options. */
  public ApiResponse spiegelSearch(SpiegelSearchParams params, RequestOptions options) {
    return call("spiegel_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Stadium Goods Product. Read a Stadium Goods product by handle or URL. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/stadiumgoods/product}
   */
  public ApiResponse stadiumgoodsProduct(StadiumgoodsProductParams params) {
    return stadiumgoodsProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/stadiumgoods/product} with per-request options. */
  public ApiResponse stadiumgoodsProduct(StadiumgoodsProductParams params, RequestOptions options) {
    return call("stadiumgoods_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Starbucks Menu. Full Starbucks menu for one café, with the default-size price of each item. Prices use browser rendering. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/starbucks/menu}
   */
  public ApiResponse starbucksMenu(StarbucksMenuParams params) {
    return starbucksMenu(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/starbucks/menu} with per-request options. */
  public ApiResponse starbucksMenu(StarbucksMenuParams params, RequestOptions options) {
    return call("starbucks_menu", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Starbucks Product. One Starbucks item at one café, with a price for every size. Get the café from Search first. Prices use browser rendering. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/starbucks/product}
   */
  public ApiResponse starbucksProduct(StarbucksProductParams params) {
    return starbucksProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/starbucks/product} with per-request options. */
  public ApiResponse starbucksProduct(StarbucksProductParams params, RequestOptions options) {
    return call("starbucks_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Starbucks Search. Nearest Starbucks cafés from coordinates or a store-locator URL. Returns address, hours, amenities, and the store number used by Menu and Product. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/starbucks/search}
   */
  public ApiResponse starbucksSearch(StarbucksSearchParams params) {
    return starbucksSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/starbucks/search} with per-request options. */
  public ApiResponse starbucksSearch(StarbucksSearchParams params, RequestOptions options) {
    return call("starbucks_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * STAT News Article. Read one STAT News story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/statnews/article}
   */
  public ApiResponse statnewsArticle(StatnewsArticleParams params) {
    return statnewsArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/statnews/article} with per-request options. */
  public ApiResponse statnewsArticle(StatnewsArticleParams params, RequestOptions options) {
    return call("statnews_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * STAT News Search. List STAT News stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/statnews/search}
   */
  public ApiResponse statnewsSearch(StatnewsSearchParams params) {
    return statnewsSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/statnews/search} with per-request options. */
  public ApiResponse statnewsSearch(StatnewsSearchParams params, RequestOptions options) {
    return call("statnews_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Stats. Infrastructure health for an engine or endpoint over the last hour. Not scoped to your account or tenant. Enabled per account: HTTP 403 means contact support to activate it. Credit cost: 0 credits per call (free of charge).
   *
   * <p>{@code GET /v2/stats}
   */
  public ApiResponse stats(StatsParams params) {
    return stats(params, RequestOptions.defaults());
  }

  /** {@code GET /v2/stats} with per-request options. */
  public ApiResponse stats(StatsParams params, RequestOptions options) {
    return call("stats", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Steam Product. Read a Steam app, including the base price and the other editions. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/steam/product}
   */
  public ApiResponse steamProduct(SteamProductParams params) {
    return steamProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/steam/product} with per-request options. */
  public ApiResponse steamProduct(SteamProductParams params, RequestOptions options) {
    return call("steam_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Steam Search. Search the Steam store and return priced game cards. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/steam/search}
   */
  public ApiResponse steamSearch(SteamSearchParams params) {
    return steamSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/steam/search} with per-request options. */
  public ApiResponse steamSearch(SteamSearchParams params, RequestOptions options) {
    return call("steam_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * StockX Product. Retrieve detailed product information from StockX, including market prices, bid/ask data, size variants, and product metadata. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/stockx/product}
   */
  public ApiResponse stockxProduct(StockxProductParams params) {
    return stockxProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/stockx/product} with per-request options. */
  public ApiResponse stockxProduct(StockxProductParams params, RequestOptions options) {
    return call("stockx_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * StockX Search. Search StockX for products by name, brand, SKU, or slug and receive a list of matching items with product IDs, slugs, images, and colorways. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/stockx/search}
   */
  public ApiResponse stockxSearch(StockxSearchParams params) {
    return stockxSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/stockx/search} with per-request options. */
  public ApiResponse stockxSearch(StockxSearchParams params, RequestOptions options) {
    return call("stockx_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * StockX Trends. Retrieve trending products on StockX by category, with options to sort by featured, most active, or release date. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/stockx/trends}
   */
  public ApiResponse stockxTrends(StockxTrendsParams params) {
    return stockxTrends(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/stockx/trends} with per-request options. */
  public ApiResponse stockxTrends(StockxTrendsParams params, RequestOptions options) {
    return call("stockx_trends", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * The Straits Times Article. Read one The Straits Times story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/straitstimes/article}
   */
  public ApiResponse straitstimesArticle(StraitstimesArticleParams params) {
    return straitstimesArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/straitstimes/article} with per-request options. */
  public ApiResponse straitstimesArticle(StraitstimesArticleParams params, RequestOptions options) {
    return call("straitstimes_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * The Straits Times Search. List The Straits Times stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/straitstimes/search}
   */
  public ApiResponse straitstimesSearch(StraitstimesSearchParams params) {
    return straitstimesSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/straitstimes/search} with per-request options. */
  public ApiResponse straitstimesSearch(StraitstimesSearchParams params, RequestOptions options) {
    return call("straitstimes_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * StubHub Event. Read one StubHub event from its URL or numeric id, including the lowest printed ticket price. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/stubhub/event}
   */
  public ApiResponse stubhubEvent(StubhubEventParams params) {
    return stubhubEvent(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/stubhub/event} with per-request options. */
  public ApiResponse stubhubEvent(StubhubEventParams params, RequestOptions options) {
    return call("stubhub_event", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * StubHub Search. Search StubHub events by keyword or by a StubHub search URL. The response is the first embedded page. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/stubhub/search}
   */
  public ApiResponse stubhubSearch(StubhubSearchParams params) {
    return stubhubSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/stubhub/search} with per-request options. */
  public ApiResponse stubhubSearch(StubhubSearchParams params, RequestOptions options) {
    return call("stubhub_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Subito Ad. Read one Subito ad from its URL, including price, place, and the published timestamp. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/subito/ad}
   */
  public ApiResponse subitoAd(SubitoAdParams params) {
    return subitoAd(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/subito/ad} with per-request options. */
  public ApiResponse subitoAd(SubitoAdParams params, RequestOptions options) {
    return call("subito_ad", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Subito Search. List Subito classifieds for a keyword or a search URL, with price, place, and the published date. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/subito/search}
   */
  public ApiResponse subitoSearch(SubitoSearchParams params) {
    return subitoSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/subito/search} with per-request options. */
  public ApiResponse subitoSearch(SubitoSearchParams params, RequestOptions options) {
    return call("subito_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Supply Chain Dive Article. Read one Supply Chain Dive story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/supplychaindive/article}
   */
  public ApiResponse supplychaindiveArticle(SupplychaindiveArticleParams params) {
    return supplychaindiveArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/supplychaindive/article} with per-request options. */
  public ApiResponse supplychaindiveArticle(SupplychaindiveArticleParams params, RequestOptions options) {
    return call("supplychaindive_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Supply Chain Dive Search. List Supply Chain Dive stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/supplychaindive/search}
   */
  public ApiResponse supplychaindiveSearch(SupplychaindiveSearchParams params) {
    return supplychaindiveSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/supplychaindive/search} with per-request options. */
  public ApiResponse supplychaindiveSearch(SupplychaindiveSearchParams params, RequestOptions options) {
    return call("supplychaindive_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * There's An AI For That Search. Search There's An AI For That for AI tools on a task. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/taaft/search}
   */
  public ApiResponse taaftSearch(TaaftSearchParams params) {
    return taaftSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/taaft/search} with per-request options. */
  public ApiResponse taaftSearch(TaaftSearchParams params, RequestOptions options) {
    return call("taaft_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * There's An AI For That Tool. Read one AI tool from There's An AI For That. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/taaft/tool}
   */
  public ApiResponse taaftTool(TaaftToolParams params) {
    return taaftTool(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/taaft/tool} with per-request options. */
  public ApiResponse taaftTool(TaaftToolParams params, RequestOptions options) {
    return call("taaft_tool", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Target Product. Get a Target.com product page: price, description, images and variations via browser rendering. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/target/product}
   */
  public ApiResponse targetProduct(TargetProductParams params) {
    return targetProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/target/product} with per-request options. */
  public ApiResponse targetProduct(TargetProductParams params, RequestOptions options) {
    return call("target_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Target Search. Search Target.com by keyword or search URL. Returns product cards with price, rating and pagination via browser rendering. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/target/search}
   */
  public ApiResponse targetSearch(TargetSearchParams params) {
    return targetSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/target/search} with per-request options. */
  public ApiResponse targetSearch(TargetSearchParams params, RequestOptions options) {
    return call("target_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * TDLR License. Fetch one TDLR license by detail id or SearchResultDetail URL, including status, subtype, DBA, and notes. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/tdlr/license}
   */
  public ApiResponse tdlrLicense(TdlrLicenseParams params) {
    return tdlrLicense(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/tdlr/license} with per-request options. */
  public ApiResponse tdlrLicense(TdlrLicenseParams params, RequestOptions options) {
    return call("tdlr_license", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * TDLR License Search. Search Texas TDLR licenses by name, city, county, or ZIP. license_type such as AIRREF is required for a useful search. 25 rows per page. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/tdlr/search}
   */
  public ApiResponse tdlrSearch(TdlrSearchParams params) {
    return tdlrSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/tdlr/search} with per-request options. */
  public ApiResponse tdlrSearch(TdlrSearchParams params, RequestOptions options) {
    return call("tdlr_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * TechCrunch Article. Read one TechCrunch story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/techcrunch/article}
   */
  public ApiResponse techcrunchArticle(TechcrunchArticleParams params) {
    return techcrunchArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/techcrunch/article} with per-request options. */
  public ApiResponse techcrunchArticle(TechcrunchArticleParams params, RequestOptions options) {
    return call("techcrunch_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * TechCrunch Search. List TechCrunch stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/techcrunch/search}
   */
  public ApiResponse techcrunchSearch(TechcrunchSearchParams params) {
    return techcrunchSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/techcrunch/search} with per-request options. */
  public ApiResponse techcrunchSearch(TechcrunchSearchParams params, RequestOptions options) {
    return call("techcrunch_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * TED Notice. TED notice profile: buyer, lots, deadline, value and documents (100 credits). Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/ted/notice}
   */
  public ApiResponse tedNotice(TedNoticeParams params) {
    return tedNotice(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/ted/notice} with per-request options. */
  public ApiResponse tedNotice(TedNoticeParams params, RequestOptions options) {
    return call("ted_notice", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * TED Search. Search TED procurement notices by keyword or filters. Returns notice cards and pagination (100 credits). Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/ted/search}
   */
  public ApiResponse tedSearch(TedSearchParams params) {
    return tedSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/ted/search} with per-request options. */
  public ApiResponse tedSearch(TedSearchParams params, RequestOptions options) {
    return call("ted_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Thalia Product. Read one Thalia product from its URL. You get price, author or brand, and the product details. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/thalia/product}
   */
  public ApiResponse thaliaProduct(ThaliaProductParams params) {
    return thaliaProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/thalia/product} with per-request options. */
  public ApiResponse thaliaProduct(ThaliaProductParams params, RequestOptions options) {
    return call("thalia_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Thalia Search. Search Thalia by keyword and page books, media, and gifts. Cards include title, price, and the product link. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/thalia/search}
   */
  public ApiResponse thaliaSearch(ThaliaSearchParams params) {
    return thaliaSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/thalia/search} with per-request options. */
  public ApiResponse thaliaSearch(ThaliaSearchParams params, RequestOptions options) {
    return call("thalia_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Thansen Product. One car part from thansen.dk. query is the full product URL. Prices stay in Danish kroner. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/thansen/product}
   */
  public ApiResponse thansenProduct(ThansenProductParams params) {
    return thansenProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/thansen/product} with per-request options. */
  public ApiResponse thansenProduct(ThansenProductParams params, RequestOptions options) {
    return call("thansen_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Thansen Search. Car parts and accessories on thansen.dk. query is a parts keyword such as oliefilter, or a full search URL. page starts at 1. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/thansen/search}
   */
  public ApiResponse thansenSearch(ThansenSearchParams params) {
    return thansenSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/thansen/search} with per-request options. */
  public ApiResponse thansenSearch(ThansenSearchParams params, RequestOptions options) {
    return call("thansen_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * The Conversation Article. Read one The Conversation story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/theconversation/article}
   */
  public ApiResponse theconversationArticle(TheconversationArticleParams params) {
    return theconversationArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/theconversation/article} with per-request options. */
  public ApiResponse theconversationArticle(TheconversationArticleParams params, RequestOptions options) {
    return call("theconversation_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * The Conversation Search. List The Conversation stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/theconversation/search}
   */
  public ApiResponse theconversationSearch(TheconversationSearchParams params) {
    return theconversationSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/theconversation/search} with per-request options. */
  public ApiResponse theconversationSearch(TheconversationSearchParams params, RequestOptions options) {
    return call("theconversation_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * The Diplomat Article. Read one The Diplomat story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/thediplomat/article}
   */
  public ApiResponse thediplomatArticle(ThediplomatArticleParams params) {
    return thediplomatArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/thediplomat/article} with per-request options. */
  public ApiResponse thediplomatArticle(ThediplomatArticleParams params, RequestOptions options) {
    return call("thediplomat_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * The Diplomat Search. List The Diplomat stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/thediplomat/search}
   */
  public ApiResponse thediplomatSearch(ThediplomatSearchParams params) {
    return thediplomatSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/thediplomat/search} with per-request options. */
  public ApiResponse thediplomatSearch(ThediplomatSearchParams params, RequestOptions options) {
    return call("thediplomat_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * TheFork Restaurant. Extract a full TheFork restaurant profile from a restaurant page URL, including ratings, tags, photo gallery, opening hours, and AI review summaries via browser rendering. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/thefork/restaurant}
   */
  public ApiResponse theforkRestaurant(TheforkRestaurantParams params) {
    return theforkRestaurant(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/thefork/restaurant} with per-request options. */
  public ApiResponse theforkRestaurant(TheforkRestaurantParams params, RequestOptions options) {
    return call("thefork_restaurant", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * TheFork Search. Search TheFork restaurants from a full search or city URL and retrieve ratings, cuisine, prices, availability, review summaries, and pagination via browser rendering. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/thefork/search}
   */
  public ApiResponse theforkSearch(TheforkSearchParams params) {
    return theforkSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/thefork/search} with per-request options. */
  public ApiResponse theforkSearch(TheforkSearchParams params, RequestOptions options) {
    return call("thefork_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * The Guardian Article. Read one The Guardian story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/theguardian/article}
   */
  public ApiResponse theguardianArticle(TheguardianArticleParams params) {
    return theguardianArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/theguardian/article} with per-request options. */
  public ApiResponse theguardianArticle(TheguardianArticleParams params, RequestOptions options) {
    return call("theguardian_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * The Guardian Search. List The Guardian stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/theguardian/search}
   */
  public ApiResponse theguardianSearch(TheguardianSearchParams params) {
    return theguardianSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/theguardian/search} with per-request options. */
  public ApiResponse theguardianSearch(TheguardianSearchParams params, RequestOptions options) {
    return call("theguardian_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * The Hacker News Article. Read one The Hacker News story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/thehackernews/article}
   */
  public ApiResponse thehackernewsArticle(ThehackernewsArticleParams params) {
    return thehackernewsArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/thehackernews/article} with per-request options. */
  public ApiResponse thehackernewsArticle(ThehackernewsArticleParams params, RequestOptions options) {
    return call("thehackernews_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * The Hacker News Search. List The Hacker News stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/thehackernews/search}
   */
  public ApiResponse thehackernewsSearch(ThehackernewsSearchParams params) {
    return thehackernewsSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/thehackernews/search} with per-request options. */
  public ApiResponse thehackernewsSearch(ThehackernewsSearchParams params, RequestOptions options) {
    return call("thehackernews_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * The Hill Article. Read one The Hill story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/thehill/article}
   */
  public ApiResponse thehillArticle(ThehillArticleParams params) {
    return thehillArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/thehill/article} with per-request options. */
  public ApiResponse thehillArticle(ThehillArticleParams params, RequestOptions options) {
    return call("thehill_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * The Hill Search. List The Hill stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/thehill/search}
   */
  public ApiResponse thehillSearch(ThehillSearchParams params) {
    return thehillSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/thehill/search} with per-request options. */
  public ApiResponse thehillSearch(ThehillSearchParams params, RequestOptions options) {
    return call("thehill_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * The Hindu Article. Read one The Hindu story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/thehindu/article}
   */
  public ApiResponse thehinduArticle(ThehinduArticleParams params) {
    return thehinduArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/thehindu/article} with per-request options. */
  public ApiResponse thehinduArticle(ThehinduArticleParams params, RequestOptions options) {
    return call("thehindu_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * The Hindu Search. List The Hindu stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/thehindu/search}
   */
  public ApiResponse thehinduSearch(ThehinduSearchParams params) {
    return thehinduSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/thehindu/search} with per-request options. */
  public ApiResponse thehinduSearch(ThehinduSearchParams params, RequestOptions options) {
    return call("thehindu_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * The Intercept Article. Read one The Intercept story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/theintercept/article}
   */
  public ApiResponse theinterceptArticle(TheinterceptArticleParams params) {
    return theinterceptArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/theintercept/article} with per-request options. */
  public ApiResponse theinterceptArticle(TheinterceptArticleParams params, RequestOptions options) {
    return call("theintercept_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * The Intercept Search. List The Intercept stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/theintercept/search}
   */
  public ApiResponse theinterceptSearch(TheinterceptSearchParams params) {
    return theinterceptSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/theintercept/search} with per-request options. */
  public ApiResponse theinterceptSearch(TheinterceptSearchParams params, RequestOptions options) {
    return call("theintercept_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * The Real Deal Article. Read one The Real Deal story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/therealdeal/article}
   */
  public ApiResponse therealdealArticle(TherealdealArticleParams params) {
    return therealdealArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/therealdeal/article} with per-request options. */
  public ApiResponse therealdealArticle(TherealdealArticleParams params, RequestOptions options) {
    return call("therealdeal_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * The Real Deal Search. List The Real Deal stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/therealdeal/search}
   */
  public ApiResponse therealdealSearch(TherealdealSearchParams params) {
    return therealdealSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/therealdeal/search} with per-request options. */
  public ApiResponse therealdealSearch(TherealdealSearchParams params, RequestOptions options) {
    return call("therealdeal_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * The Record Article. Read one The Record story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/therecord/article}
   */
  public ApiResponse therecordArticle(TherecordArticleParams params) {
    return therecordArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/therecord/article} with per-request options. */
  public ApiResponse therecordArticle(TherecordArticleParams params, RequestOptions options) {
    return call("therecord_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * The Record Search. List The Record stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/therecord/search}
   */
  public ApiResponse therecordSearch(TherecordSearchParams params) {
    return therecordSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/therecord/search} with per-request options. */
  public ApiResponse therecordSearch(TherecordSearchParams params, RequestOptions options) {
    return call("therecord_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * The Verge Article. Read one The Verge story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/theverge/article}
   */
  public ApiResponse thevergeArticle(ThevergeArticleParams params) {
    return thevergeArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/theverge/article} with per-request options. */
  public ApiResponse thevergeArticle(ThevergeArticleParams params, RequestOptions options) {
    return call("theverge_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * The Verge Search. List The Verge stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/theverge/search}
   */
  public ApiResponse thevergeSearch(ThevergeSearchParams params) {
    return thevergeSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/theverge/search} with per-request options. */
  public ApiResponse thevergeSearch(ThevergeSearchParams params, RequestOptions options) {
    return call("theverge_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Thomasnet Company. Get a full Thomasnet supplier profile from a company URL, including contact details, product categories, and business information. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/thomasnet/company}
   */
  public ApiResponse thomasnetCompany(ThomasnetCompanyParams params) {
    return thomasnetCompany(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/thomasnet/company} with per-request options. */
  public ApiResponse thomasnetCompany(ThomasnetCompanyParams params, RequestOptions options) {
    return call("thomasnet_company", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Thomasnet Search. Search Thomasnet suppliers from a search or category URL and get company listings, filters, name suggestions, and pagination. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/thomasnet/search}
   */
  public ApiResponse thomasnetSearch(ThomasnetSearchParams params) {
    return thomasnetSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/thomasnet/search} with per-request options. */
  public ApiResponse thomasnetSearch(ThomasnetSearchParams params, RequestOptions options) {
    return call("thomasnet_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Ticketmaster Event. Fetch one Ticketmaster event from a slugged event URL. The slug is searched and the matching event id is returned with the venue address. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/ticketmaster/event}
   */
  public ApiResponse ticketmasterEvent(TicketmasterEventParams params) {
    return ticketmasterEvent(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/ticketmaster/event} with per-request options. */
  public ApiResponse ticketmasterEvent(TicketmasterEventParams params, RequestOptions options) {
    return call("ticketmaster_event", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Ticketmaster Search. Search Ticketmaster events by keyword. Returns event cards, including Ticketweb partner rows, and pagination. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/ticketmaster/search}
   */
  public ApiResponse ticketmasterSearch(TicketmasterSearchParams params) {
    return ticketmasterSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/ticketmaster/search} with per-request options. */
  public ApiResponse ticketmasterSearch(TicketmasterSearchParams params, RequestOptions options) {
    return call("ticketmaster_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * TikTok Post. One TikTok video. query is the full video URL, /&#64;handle/video/{id}. A profile URL belongs on /v2/tiktok/user/info. The response includes the description, author, cover, duration, music, and the counts the page publishes. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/tiktok/post/info}
   */
  public ApiResponse tiktokPostInfo(TiktokPostInfoParams params) {
    return tiktokPostInfo(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/tiktok/post/info} with per-request options. */
  public ApiResponse tiktokPostInfo(TiktokPostInfoParams params, RequestOptions options) {
    return call("tiktok_post_info", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * TikTok User Info. One TikTok profile. query is a handle, &#64;handle, or the profile URL. A video URL belongs on /v2/tiktok/post/info. A hyphen is not a handle. The response includes the name, bio, website, followers, following, likes, and video count. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/tiktok/user/info}
   */
  public ApiResponse tiktokUserInfo(TiktokUserInfoParams params) {
    return tiktokUserInfo(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/tiktok/user/info} with per-request options. */
  public ApiResponse tiktokUserInfo(TiktokUserInfoParams params, RequestOptions options) {
    return call("tiktok_user_info", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * TikTok Top Ads Ad. Get one TikTok Creative Center Top Ad by URL or id: creative, landing page, CTR, and engagement (100 credits). Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/tiktoktopads/ad}
   */
  public ApiResponse tiktoktopadsAd(TiktoktopadsAdParams params) {
    return tiktoktopadsAd(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/tiktoktopads/ad} with per-request options. */
  public ApiResponse tiktoktopadsAd(TiktoktopadsAdParams params, RequestOptions options) {
    return call("tiktoktopads_ad", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * TikTok Top Ads Search. Search TikTok Creative Center Top Ads by region, objective, period, and keyword. Returns ad cards and pagination (100 credits). Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/tiktoktopads/search}
   */
  public ApiResponse tiktoktopadsSearch(TiktoktopadsSearchParams params) {
    return tiktoktopadsSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/tiktoktopads/search} with per-request options. */
  public ApiResponse tiktoktopadsSearch(TiktoktopadsSearchParams params, RequestOptions options) {
    return call("tiktoktopads_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Time Article. Read one Time story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/time/article}
   */
  public ApiResponse timeArticle(TimeArticleParams params) {
    return timeArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/time/article} with per-request options. */
  public ApiResponse timeArticle(TimeArticleParams params, RequestOptions options) {
    return call("time_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Time Search. List Time stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/time/search}
   */
  public ApiResponse timeSearch(TimeSearchParams params) {
    return timeSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/time/search} with per-request options. */
  public ApiResponse timeSearch(TimeSearchParams params, RequestOptions options) {
    return call("time_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * The Times of India Article. Read one The Times of India story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/timesofindia/article}
   */
  public ApiResponse timesofindiaArticle(TimesofindiaArticleParams params) {
    return timesofindiaArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/timesofindia/article} with per-request options. */
  public ApiResponse timesofindiaArticle(TimesofindiaArticleParams params, RequestOptions options) {
    return call("timesofindia_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * The Times of India Search. List The Times of India stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/timesofindia/search}
   */
  public ApiResponse timesofindiaSearch(TimesofindiaSearchParams params) {
    return timesofindiaSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/timesofindia/search} with per-request options. */
  public ApiResponse timesofindiaSearch(TimesofindiaSearchParams params, RequestOptions options) {
    return call("timesofindia_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * TinyLaunch Product. Fetch one TinyLaunch launch, including description, maker, website, screenshots, and comments. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/tinylaunch/product}
   */
  public ApiResponse tinylaunchProduct(TinylaunchProductParams params) {
    return tinylaunchProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/tinylaunch/product} with per-request options. */
  public ApiResponse tinylaunchProduct(TinylaunchProductParams params, RequestOptions options) {
    return call("tinylaunch_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * TinyLaunch Search. List TinyLaunch launches for the current period, a past week, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/tinylaunch/search}
   */
  public ApiResponse tinylaunchSearch(TinylaunchSearchParams params) {
    return tinylaunchSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/tinylaunch/search} with per-request options. */
  public ApiResponse tinylaunchSearch(TinylaunchSearchParams params, RequestOptions options) {
    return call("tinylaunch_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Tori Ad. One Tori classified. query is the full ad URL from a search result. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/tori/ad}
   */
  public ApiResponse toriAd(ToriAdParams params) {
    return toriAd(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/tori/ad} with per-request options. */
  public ApiResponse toriAd(ToriAdParams params, RequestOptions options) {
    return call("tori_ad", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Tori Search. Tori classifieds search. query is a keyword such as pyora, or a results URL. page starts at 1. Tori, the Finnish general for-sale marketplace at /recommerce/forsale. Vehicle sections are not searched. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/tori/search}
   */
  public ApiResponse toriSearch(ToriSearchParams params) {
    return toriSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/tori/search} with per-request options. */
  public ApiResponse toriSearch(ToriSearchParams params, RequestOptions options) {
    return call("tori_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Trade-A-Plane Listing. Read one Trade-A-Plane aircraft listing from its URL. You get the asking price, the airframe details, and the seller. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/tradeaplane/listing}
   */
  public ApiResponse tradeaplaneListing(TradeaplaneListingParams params) {
    return tradeaplaneListing(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/tradeaplane/listing} with per-request options. */
  public ApiResponse tradeaplaneListing(TradeaplaneListingParams params, RequestOptions options) {
    return call("tradeaplane_listing", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Trade-A-Plane Search. Search Trade-A-Plane aircraft listings by keyword and page the results. Cards include title, price, and the listing link. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/tradeaplane/search}
   */
  public ApiResponse tradeaplaneSearch(TradeaplaneSearchParams params) {
    return tradeaplaneSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/tradeaplane/search} with per-request options. */
  public ApiResponse tradeaplaneSearch(TradeaplaneSearchParams params, RequestOptions options) {
    return call("tradeaplane_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Tradera Ad. One Tradera ad. query is the full item URL from search. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/tradera/ad}
   */
  public ApiResponse traderaAd(TraderaAdParams params) {
    return traderaAd(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/tradera/ad} with per-request options. */
  public ApiResponse traderaAd(TraderaAdParams params, RequestOptions options) {
    return call("tradera_ad", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Tradera Search. Auctions and buy-now ads on tradera.com. query is a keyword such as lampa, or a full search URL. page starts at 1 and maps to paging. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/tradera/search}
   */
  public ApiResponse traderaSearch(TraderaSearchParams params) {
    return traderaSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/tradera/search} with per-request options. */
  public ApiResponse traderaSearch(TraderaSearchParams params, RequestOptions options) {
    return call("tradera_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Trustpilot Company Info. Retrieve Trustpilot company profile data, including trust score, star rating, categories, contact info, and review response behavior. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/trustpilot/company/info}
   */
  public ApiResponse trustpilotCompanyInfo(TrustpilotCompanyInfoParams params) {
    return trustpilotCompanyInfo(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/trustpilot/company/info} with per-request options. */
  public ApiResponse trustpilotCompanyInfo(TrustpilotCompanyInfoParams params, RequestOptions options) {
    return call("trustpilot_company_info", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Tutti Ad. Read one Tutti ad, including price, location, and the published timestamp. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/tutti/ad}
   */
  public ApiResponse tuttiAd(TuttiAdParams params) {
    return tuttiAd(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/tutti/ad} with per-request options. */
  public ApiResponse tuttiAd(TuttiAdParams params, RequestOptions options) {
    return call("tutti_ad", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Tutti Search. List Tutti classifieds from a search URL, with price, location, and the published timestamp. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/tutti/search}
   */
  public ApiResponse tuttiSearch(TuttiSearchParams params) {
    return tuttiSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/tutti/search} with per-request options. */
  public ApiResponse tuttiSearch(TuttiSearchParams params, RequestOptions options) {
    return call("tutti_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * 2dehands Ad. Read one 2dehands ad, including its price, location, date, description, images, and seller. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/tweedehands/ad}
   */
  public ApiResponse tweedehandsAd(TweedehandsAdParams params) {
    return tweedehandsAd(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/tweedehands/ad} with per-request options. */
  public ApiResponse tweedehandsAd(TweedehandsAdParams params, RequestOptions options) {
    return call("tweedehands_ad", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * 2dehands Search. List 2dehands classifieds for a keyword or a search URL, with price, location, and the date the card shows. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/tweedehands/search}
   */
  public ApiResponse tweedehandsSearch(TweedehandsSearchParams params) {
    return tweedehandsSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/tweedehands/search} with per-request options. */
  public ApiResponse tweedehandsSearch(TweedehandsSearchParams params, RequestOptions options) {
    return call("tweedehands_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Uneed Alternatives. List the alternatives written up on an Uneed alternatives page. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/uneed/alternatives}
   */
  public ApiResponse uneedAlternatives(UneedAlternativesParams params) {
    return uneedAlternatives(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/uneed/alternatives} with per-request options. */
  public ApiResponse uneedAlternatives(UneedAlternativesParams params, RequestOptions options) {
    return call("uneed_alternatives", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Uneed Product. Retrieve one Uneed product, including its description, maker, images, and similar products. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/uneed/product}
   */
  public ApiResponse uneedProduct(UneedProductParams params) {
    return uneedProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/uneed/product} with per-request options. */
  public ApiResponse uneedProduct(UneedProductParams params, RequestOptions options) {
    return call("uneed_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Uneed Search. List Uneed products from the daily homepage or from a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/uneed/search}
   */
  public ApiResponse uneedSearch(UneedSearchParams params) {
    return uneedSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/uneed/search} with per-request options. */
  public ApiResponse uneedSearch(UneedSearchParams params, RequestOptions options) {
    return call("uneed_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Uniqlo Product. Read a Uniqlo product for the UK or France. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/uniqlo/product}
   */
  public ApiResponse uniqloProduct(UniqloProductParams params) {
    return uniqloProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/uniqlo/product} with per-request options. */
  public ApiResponse uniqloProduct(UniqloProductParams params, RequestOptions options) {
    return call("uniqlo_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Untappd Beer. Read one Untappd beer, including ABV, IBU, and brewery. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/untappd/beer}
   */
  public ApiResponse untappdBeer(UntappdBeerParams params) {
    return untappdBeer(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/untappd/beer} with per-request options. */
  public ApiResponse untappdBeer(UntappdBeerParams params, RequestOptions options) {
    return call("untappd_beer", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Untappd Search. Search Untappd beers by keyword. Cards include brewery, ABV, and IBU. next is null when Untappd does not expose a next page. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/untappd/search}
   */
  public ApiResponse untappdSearch(UntappdSearchParams params) {
    return untappdSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/untappd/search} with per-request options. */
  public ApiResponse untappdSearch(UntappdSearchParams params, RequestOptions options) {
    return call("untappd_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Upwork Freelancer. Upwork Freelancer API: fetch public freelancer profile data from a profile ID, username or URL. Returns bio, hourly rate, skills, ratings and agency info via browser rendering. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/upwork/freelancer}
   */
  public ApiResponse upworkFreelancer(UpworkFreelancerParams params) {
    return upworkFreelancer(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/upwork/freelancer} with per-request options. */
  public ApiResponse upworkFreelancer(UpworkFreelancerParams params, RequestOptions options) {
    return call("upwork_freelancer", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Upwork Jobs. Upwork Jobs API: search freelance job listings by skill slug or URL. Returns budgets, skills, experience level and pagination via browser rendering. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/upwork/jobs}
   */
  public ApiResponse upworkJobs(UpworkJobsParams params) {
    return upworkJobs(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/upwork/jobs} with per-request options. */
  public ApiResponse upworkJobs(UpworkJobsParams params, RequestOptions options) {
    return call("upwork_jobs", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Upwork Services. Upwork Services API: browse Project Catalog listings by category slug or URL. Returns prices, product IDs and pagination via browser rendering. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/upwork/services}
   */
  public ApiResponse upworkServices(UpworkServicesParams params) {
    return upworkServices(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/upwork/services} with per-request options. */
  public ApiResponse upworkServices(UpworkServicesParams params, RequestOptions options) {
    return call("upwork_services", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Upwork Services Info. Upwork Services Info API: fetch Project Catalog product details from a product URL. Returns packages, pricing, seller, media and breadcrumbs via browser rendering. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/upwork/services/info}
   */
  public ApiResponse upworkServicesInfo(UpworkServicesInfoParams params) {
    return upworkServicesInfo(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/upwork/services/info} with per-request options. */
  public ApiResponse upworkServicesInfo(UpworkServicesInfoParams params, RequestOptions options) {
    return call("upwork_services_info", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Usage. Retrieve real-time usage statistics and credit balance for your Piloterr account. Credit cost: 0 credits per call (free of charge).
   *
   * <p>{@code GET /v2/usage}
   */
  public ApiResponse usage() {
    return usage(RequestOptions.defaults());
  }

  /** {@code GET /v2/usage} with per-request options. */
  public ApiResponse usage(RequestOptions options) {
    return call("usage", Map.of(), options);
  }

  /**
   * USAspending Award. Fetch one US federal award by its generated id or by a usaspending.gov award URL. Amounts are a number plus a display string. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/usaspending/award}
   */
  public ApiResponse usaspendingAward(UsaspendingAwardParams params) {
    return usaspendingAward(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/usaspending/award} with per-request options. */
  public ApiResponse usaspendingAward(UsaspendingAwardParams params, RequestOptions options) {
    return call("usaspending_award", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * USAspending Search. Search US federal awards by keyword. award_type selects one group: contract (default), grant, idv, or loan. Amounts are a number plus a display string. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/usaspending/search}
   */
  public ApiResponse usaspendingSearch(UsaspendingSearchParams params) {
    return usaspendingSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/usaspending/search} with per-request options. */
  public ApiResponse usaspendingSearch(UsaspendingSearchParams params, RequestOptions options) {
    return call("usaspending_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * USA Today Article. Read one USA Today story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/usatoday/article}
   */
  public ApiResponse usatodayArticle(UsatodayArticleParams params) {
    return usatodayArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/usatoday/article} with per-request options. */
  public ApiResponse usatodayArticle(UsatodayArticleParams params, RequestOptions options) {
    return call("usatoday_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * USA Today Search. List USA Today stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/usatoday/search}
   */
  public ApiResponse usatodaySearch(UsatodaySearchParams params) {
    return usatodaySearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/usatoday/search} with per-request options. */
  public ApiResponse usatodaySearch(UsatodaySearchParams params, RequestOptions options) {
    return call("usatoday_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Utility Dive Article. Read one Utility Dive story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/utilitydive/article}
   */
  public ApiResponse utilitydiveArticle(UtilitydiveArticleParams params) {
    return utilitydiveArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/utilitydive/article} with per-request options. */
  public ApiResponse utilitydiveArticle(UtilitydiveArticleParams params, RequestOptions options) {
    return call("utilitydive_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Utility Dive Search. List Utility Dive stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/utilitydive/search}
   */
  public ApiResponse utilitydiveSearch(UtilitydiveSearchParams params) {
    return utilitydiveSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/utilitydive/search} with per-request options. */
  public ApiResponse utilitydiveSearch(UtilitydiveSearchParams params, RequestOptions options) {
    return call("utilitydive_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * 20 Minutes Article. Read one 20 Minutes story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/20minutes/article}
   */
  public ApiResponse v20minutesArticle(V20minutesArticleParams params) {
    return v20minutesArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/20minutes/article} with per-request options. */
  public ApiResponse v20minutesArticle(V20minutesArticleParams params, RequestOptions options) {
    return call("v_20minutes_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * 20 Minutes Search. List 20 Minutes stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/20minutes/search}
   */
  public ApiResponse v20minutesSearch(V20minutesSearchParams params) {
    return v20minutesSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/20minutes/search} with per-request options. */
  public ApiResponse v20minutesSearch(V20minutesSearchParams params, RequestOptions options) {
    return call("v_20minutes_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Variety Article. Read one Variety story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/variety/article}
   */
  public ApiResponse varietyArticle(VarietyArticleParams params) {
    return varietyArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/variety/article} with per-request options. */
  public ApiResponse varietyArticle(VarietyArticleParams params, RequestOptions options) {
    return call("variety_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Variety Search. List Variety stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/variety/search}
   */
  public ApiResponse varietySearch(VarietySearchParams params) {
    return varietySearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/variety/search} with per-request options. */
  public ApiResponse varietySearch(VarietySearchParams params, RequestOptions options) {
    return call("variety_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Verkkokauppa Product. One product on verkkokauppa.com. query is the full product URL. Prices stay in EUR. Sony WH-1000XM6 is 339 EUR, displayed 339,00, brand Sony, sku 986497, availability in stock. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/verkkokauppa/product}
   */
  public ApiResponse verkkokauppaProduct(VerkkokauppaProductParams params) {
    return verkkokauppaProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/verkkokauppa/product} with per-request options. */
  public ApiResponse verkkokauppaProduct(VerkkokauppaProductParams params, RequestOptions options) {
    return call("verkkokauppa_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Verkkokauppa Search. Search verkkokauppa.com. query is a keyword such as sony, or a full search URL. Prices stay in EUR. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/verkkokauppa/search}
   */
  public ApiResponse verkkokauppaSearch(VerkkokauppaSearchParams params) {
    return verkkokauppaSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/verkkokauppa/search} with per-request options. */
  public ApiResponse verkkokauppaSearch(VerkkokauppaSearchParams params, RequestOptions options) {
    return call("verkkokauppa_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Vestiaire Collective Product. Fetch one Vestiaire Collective listing by product URL. The response is a flat object with price, size, condition, and seller. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/vestiairecollective/product}
   */
  public ApiResponse vestiairecollectiveProduct(VestiairecollectiveProductParams params) {
    return vestiairecollectiveProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/vestiairecollective/product} with per-request options. */
  public ApiResponse vestiairecollectiveProduct(VestiairecollectiveProductParams params, RequestOptions options) {
    return call("vestiairecollective_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Vestiaire Collective Search. Search Vestiaire Collective by keyword or catalog URL. Each card has brand, name, price, size, and a product link. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/vestiairecollective/search}
   */
  public ApiResponse vestiairecollectiveSearch(VestiairecollectiveSearchParams params) {
    return vestiairecollectiveSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/vestiairecollective/search} with per-request options. */
  public ApiResponse vestiairecollectiveSearch(VestiairecollectiveSearchParams params, RequestOptions options) {
    return call("vestiairecollective_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * VG247 Article. Read one VG247 story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/vg247/article}
   */
  public ApiResponse vg247Article(Vg247ArticleParams params) {
    return vg247Article(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/vg247/article} with per-request options. */
  public ApiResponse vg247Article(Vg247ArticleParams params, RequestOptions options) {
    return call("vg247_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * VG247 Search. List VG247 stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/vg247/search}
   */
  public ApiResponse vg247Search(Vg247SearchParams params) {
    return vg247Search(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/vg247/search} with per-request options. */
  public ApiResponse vg247Search(Vg247SearchParams params, RequestOptions options) {
    return call("vg247_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Viking Ocean Cruises Search. Search Viking ocean cruise itineraries by region or from a search URL. Each itinerary includes the route, the departure range, and the starting fare in US dollars. country, office, and currency on the URL leave the US catalog unchanged. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/vikingcruises/search}
   */
  public ApiResponse vikingcruisesSearch(VikingcruisesSearchParams params) {
    return vikingcruisesSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/vikingcruises/search} with per-request options. */
  public ApiResponse vikingcruisesSearch(VikingcruisesSearchParams params, RequestOptions options) {
    return call("vikingcruises_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Vinted Item. Fetch a Vinted listing by item URL or numeric ID. Parses the public item page (Next.js payload), returns a normalized snake_case object with photos, attributes, shipping, pricing, and optional seller profile. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/vinted/item}
   */
  public ApiResponse vintedItem(VintedItemParams params) {
    return vintedItem(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/vinted/item} with per-request options. */
  public ApiResponse vintedItem(VintedItemParams params, RequestOptions options) {
    return call("vinted_item", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Vinted Search. Search Vinted second-hand listings by keyword or catalog URL across vinted.fr, vinted.com and other domains. Returns results and pagination. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/vinted/search}
   */
  public ApiResponse vintedSearch(VintedSearchParams params) {
    return vintedSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/vinted/search} with per-request options. */
  public ApiResponse vintedSearch(VintedSearchParams params, RequestOptions options) {
    return call("vinted_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Vinted User Info. Retrieve public Vinted seller profile by member URL or user ID. Returns the raw /api/v2/users/{id} object: login, photo, feedback stats, followers, verification, bundle discounts, and listing counts. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/vinted/user/info}
   */
  public ApiResponse vintedUserInfo(VintedUserInfoParams params) {
    return vintedUserInfo(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/vinted/user/info} with per-request options. */
  public ApiResponse vintedUserInfo(VintedUserInfoParams params, RequestOptions options) {
    return call("vinted_user_info", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Virgin Voyages Sailing. Fetch one Virgin Voyages itinerary. Returns the from-price, the ships, and every departure on that itinerary. Pass currency as USD, GBP, AUD, CAD, EUR, or NZD, or leave it empty for the visitor market. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/virginvoyages/sailing}
   */
  public ApiResponse virginvoyagesSailing(VirginvoyagesSailingParams params) {
    return virginvoyagesSailing(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/virginvoyages/sailing} with per-request options. */
  public ApiResponse virginvoyagesSailing(VirginvoyagesSailingParams params, RequestOptions options) {
    return call("virginvoyages_sailing", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Virgin Voyages Search. Search Virgin Voyages departures on the voyage planner. Each page returns 20 sailings, with the ship, dates, departure port, and the per-sailor price. A keyword such as Caribbean filters before paging. Pass currency as USD, GBP, AUD, CAD,… Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/virginvoyages/search}
   */
  public ApiResponse virginvoyagesSearch(VirginvoyagesSearchParams params) {
    return virginvoyagesSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/virginvoyages/search} with per-request options. */
  public ApiResponse virginvoyagesSearch(VirginvoyagesSearchParams params, RequestOptions options) {
    return call("virginvoyages_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Vivanuncios Ad. Read one Vivanuncios listing from its URL. Returns the price, the covered area, the address and the full listing text. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/vivanuncios/ad}
   */
  public ApiResponse vivanunciosAd(VivanunciosAdParams params) {
    return vivanunciosAd(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/vivanuncios/ad} with per-request options. */
  public ApiResponse vivanunciosAd(VivanunciosAdParams params, RequestOptions options) {
    return call("vivanuncios_ad", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Vivanuncios Search. Search Vivanuncios listings by place or results URL. Returns price, location, area and pagination. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/vivanuncios/search}
   */
  public ApiResponse vivanunciosSearch(VivanunciosSearchParams params) {
    return vivanunciosSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/vivanuncios/search} with per-request options. */
  public ApiResponse vivanunciosSearch(VivanunciosSearchParams params, RequestOptions options) {
    return call("vivanuncios_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Viva Real Property. Read one Viva Real property from its URL. The price follows the operation of that URL, so a sale link stays a sale price. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/vivareal/property}
   */
  public ApiResponse vivarealProperty(VivarealPropertyParams params) {
    return vivarealProperty(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/vivareal/property} with per-request options. */
  public ApiResponse vivarealProperty(VivarealPropertyParams params, RequestOptions options) {
    return call("vivareal_property", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Viva Real Search. Search Viva Real by city and operation, sale or rent. Page with pagina. Development cards and 'from' prices are left out. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/vivareal/search}
   */
  public ApiResponse vivarealSearch(VivarealSearchParams params) {
    return vivarealSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/vivareal/search} with per-request options. */
  public ApiResponse vivarealSearch(VivarealSearchParams params, RequestOptions options) {
    return call("vivareal_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Vox Article. Read one Vox story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/vox/article}
   */
  public ApiResponse voxArticle(VoxArticleParams params) {
    return voxArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/vox/article} with per-request options. */
  public ApiResponse voxArticle(VoxArticleParams params, RequestOptions options) {
    return call("vox_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Vox Search. List Vox stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/vox/search}
   */
  public ApiResponse voxSearch(VoxSearchParams params) {
    return voxSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/vox/search} with per-request options. */
  public ApiResponse voxSearch(VoxSearchParams params, RequestOptions options) {
    return call("vox_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Wallapop Ad. Read one Wallapop ad from its URL, including price, city, and the modification time the page publishes. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/wallapop/ad}
   */
  public ApiResponse wallapopAd(WallapopAdParams params) {
    return wallapopAd(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/wallapop/ad} with per-request options. */
  public ApiResponse wallapopAd(WallapopAdParams params, RequestOptions options) {
    return call("wallapop_ad", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Wallapop Search. List Wallapop classifieds for a keyword or a search URL, with the title, link, and price shown on each card. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/wallapop/search}
   */
  public ApiResponse wallapopSearch(WallapopSearchParams params) {
    return wallapopSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/wallapop/search} with per-request options. */
  public ApiResponse wallapopSearch(WallapopSearchParams params, RequestOptions options) {
    return call("wallapop_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Walmart Product. Walmart product by URL or item id. Returns price, specifications, images, fulfillment options, seller offers, and a review summary. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/walmart/product}
   */
  public ApiResponse walmartProduct(WalmartProductParams params) {
    return walmartProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/walmart/product} with per-request options. */
  public ApiResponse walmartProduct(WalmartProductParams params, RequestOptions options) {
    return call("walmart_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Walmart Reviews. Walmart reviews by item id or URL. Returns the star breakdown, highlighted reviews, mentions, and one page of customer reviews. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/walmart/reviews}
   */
  public ApiResponse walmartReviews(WalmartReviewsParams params) {
    return walmartReviews(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/walmart/reviews} with per-request options. */
  public ApiResponse walmartReviews(WalmartReviewsParams params, RequestOptions options) {
    return call("walmart_reviews", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Walmart Search. Search Walmart by keyword or search URL. Returns product cards with offer price, unit price, rating, seller, shipping flags, and pagination. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/walmart/search}
   */
  public ApiResponse walmartSearch(WalmartSearchParams params) {
    return walmartSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/walmart/search} with per-request options. */
  public ApiResponse walmartSearch(WalmartSearchParams params, RequestOptions options) {
    return call("walmart_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Walmart Seller. Walmart seller by catalog id or URL. Returns the seller profile and one page of that seller's products. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/walmart/seller}
   */
  public ApiResponse walmartSeller(WalmartSellerParams params) {
    return walmartSeller(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/walmart/seller} with per-request options. */
  public ApiResponse walmartSeller(WalmartSellerParams params, RequestOptions options) {
    return call("walmart_seller", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Walmart Suggest. Get Walmart.com search autocomplete suggestions for a keyword via browser rendering, with optional US ZIP code localization. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/walmart/suggest}
   */
  public ApiResponse walmartSuggest(WalmartSuggestParams params) {
    return walmartSuggest(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/walmart/suggest} with per-request options. */
  public ApiResponse walmartSuggest(WalmartSuggestParams params, RequestOptions options) {
    return call("walmart_suggest", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * War on the Rocks Article. Read one War on the Rocks story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/warontherocks/article}
   */
  public ApiResponse warontherocksArticle(WarontherocksArticleParams params) {
    return warontherocksArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/warontherocks/article} with per-request options. */
  public ApiResponse warontherocksArticle(WarontherocksArticleParams params, RequestOptions options) {
    return call("warontherocks_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * War on the Rocks Search. List War on the Rocks stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/warontherocks/search}
   */
  public ApiResponse warontherocksSearch(WarontherocksSearchParams params) {
    return warontherocksSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/warontherocks/search} with per-request options. */
  public ApiResponse warontherocksSearch(WarontherocksSearchParams params, RequestOptions options) {
    return call("warontherocks_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * The Washington Post Article. Read one The Washington Post story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/washingtonpost/article}
   */
  public ApiResponse washingtonpostArticle(WashingtonpostArticleParams params) {
    return washingtonpostArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/washingtonpost/article} with per-request options. */
  public ApiResponse washingtonpostArticle(WashingtonpostArticleParams params, RequestOptions options) {
    return call("washingtonpost_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * The Washington Post Search. List The Washington Post stories from the front page, a section URL, or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/washingtonpost/search}
   */
  public ApiResponse washingtonpostSearch(WashingtonpostSearchParams params) {
    return washingtonpostSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/washingtonpost/search} with per-request options. */
  public ApiResponse washingtonpostSearch(WashingtonpostSearchParams params, RequestOptions options) {
    return call("washingtonpost_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Website Antibot. Detect which anti-bot protection protects a website before you scrape. Get the vendor, confidence level, and matching clues from a single URL check. Credit cost: 100 credits per call.
   *
   * <p>{@code GET /v2/website/antibot}
   */
  public ApiResponse websiteAntibot(WebsiteAntibotParams params) {
    return websiteAntibot(params, RequestOptions.defaults());
  }

  /** {@code GET /v2/website/antibot} with per-request options. */
  public ApiResponse websiteAntibot(WebsiteAntibotParams params, RequestOptions options) {
    return call("website_antibot", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Website Crawler. Fetch public pages with fast HTTP crawling (no JavaScript). Best first choice for static or server-rendered HTML; use Rendering or WebUnlocker when JS or anti-bot blocks you. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/website/crawler}
   */
  public ApiResponse websiteCrawler(WebsiteCrawlerParams params) {
    return websiteCrawler(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/website/crawler} with per-request options. */
  public ApiResponse websiteCrawler(WebsiteCrawlerParams params, RequestOptions options) {
    return call("website_crawler", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Website Email Phone Extractor. Extract emails and phone numbers from websites for comprehensive contact details, including social media profiles across 12+ platforms. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/website/email_phone_extractor}
   */
  public ApiResponse websiteEmailPhoneExtractor(WebsiteEmailPhoneExtractorParams params) {
    return websiteEmailPhoneExtractor(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/website/email_phone_extractor} with per-request options. */
  public ApiResponse websiteEmailPhoneExtractor(WebsiteEmailPhoneExtractorParams params, RequestOptions options) {
    return call("website_email_phone_extractor", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Website Rendering. Render JavaScript-heavy pages in a headless browser and return post-render HTML. Use when Crawler returns empty DOM; escalate to WebUnlocker if bot protection blocks the session. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/website/rendering}
   */
  public ApiResponse websiteRendering(WebsiteRenderingParams params) {
    return websiteRendering(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/website/rendering} with per-request options. */
  public ApiResponse websiteRendering(WebsiteRenderingParams params, RequestOptions options) {
    return call("website_rendering", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Website Screenshot. Browser-like Screenshot API that captures webpages as PNG/JPEG/WebP or PDF for previews, QA, reporting, monitoring, and archiving no headless setup. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/website/screenshot}
   */
  public ApiResponse websiteScreenshot(WebsiteScreenshotParams params) {
    return websiteScreenshot(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/website/screenshot} with per-request options. */
  public ApiResponse websiteScreenshot(WebsiteScreenshotParams params, RequestOptions options) {
    return call("website_screenshot", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Website Technology. Identify the technologies behind any website CMS, frameworks, analytics, CDN, hosting, and more, for competitive market analysis and technological insight. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/website/technology}
   */
  public ApiResponse websiteTechnology(WebsiteTechnologyParams params) {
    return websiteTechnology(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/website/technology} with per-request options. */
  public ApiResponse websiteTechnology(WebsiteTechnologyParams params, RequestOptions options) {
    return call("website_technology", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Website WebUnlocker. Bypass advanced anti-bot systems (Cloudflare, DataDome, Akamai, PerimeterX) on whitelisted domains. Combines browser rendering and unlock tooling; use after Crawler and Rendering fail. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/website/webunlocker}
   */
  public ApiResponse websiteWebunlocker(WebsiteWebunlockerParams params) {
    return websiteWebunlocker(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/website/webunlocker} with per-request options. */
  public ApiResponse websiteWebunlocker(WebsiteWebunlockerParams params, RequestOptions options) {
    return call("website_webunlocker", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Weibo Post Info. Retrieve one public Weibo post by post id, including text, images, publish time, engagement counts, and author profile. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/weibo/post/info}
   */
  public ApiResponse weiboPostInfo(WeiboPostInfoParams params) {
    return weiboPostInfo(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/weibo/post/info} with per-request options. */
  public ApiResponse weiboPostInfo(WeiboPostInfoParams params, RequestOptions options) {
    return call("weibo_post_info", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Weibo Search. Search public Weibo posts by keywords. Each post includes the author, text, publish time, engagement counts, image, and video link. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/weibo/search}
   */
  public ApiResponse weiboSearch(WeiboSearchParams params) {
    return weiboSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/weibo/search} with per-request options. */
  public ApiResponse weiboSearch(WeiboSearchParams params, RequestOptions options) {
    return call("weibo_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Welcome to the Jungle Company. Welcome to the Jungle company profile: headcount, offices, sectors and website (100 credits). Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/welcometothejungle/company}
   */
  public ApiResponse welcometothejungleCompany(WelcometothejungleCompanyParams params) {
    return welcometothejungleCompany(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/welcometothejungle/company} with per-request options. */
  public ApiResponse welcometothejungleCompany(WelcometothejungleCompanyParams params, RequestOptions options) {
    return call("welcometothejungle_company", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Welcome to the Jungle Search. Search Welcome to the Jungle jobs. Returns offer cards and pagination (100 credits). Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/welcometothejungle/search}
   */
  public ApiResponse welcometothejungleSearch(WelcometothejungleSearchParams params) {
    return welcometothejungleSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/welcometothejungle/search} with per-request options. */
  public ApiResponse welcometothejungleSearch(WelcometothejungleSearchParams params, RequestOptions options) {
    return call("welcometothejungle_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Wellfound Company Info. Retrieve startup and company data from Wellfound (formerly AngelList), including description, funding, team size, hiring status, and social links. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/wellfound/company/info}
   */
  public ApiResponse wellfoundCompanyInfo(WellfoundCompanyInfoParams params) {
    return wellfoundCompanyInfo(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/wellfound/company/info} with per-request options. */
  public ApiResponse wellfoundCompanyInfo(WellfoundCompanyInfoParams params, RequestOptions options) {
    return call("wellfound_company_info", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Whatnot Product. Get one Whatnot listing, including price, seller, and the created date when the page prints one. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/whatnot/product}
   */
  public ApiResponse whatnotProduct(WhatnotProductParams params) {
    return whatnotProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/whatnot/product} with per-request options. */
  public ApiResponse whatnotProduct(WhatnotProductParams params, RequestOptions options) {
    return call("whatnot_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Whatnot Search. List Whatnot live shows and product listings for a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/whatnot/search}
   */
  public ApiResponse whatnotSearch(WhatnotSearchParams params) {
    return whatnotSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/whatnot/search} with per-request options. */
  public ApiResponse whatnotSearch(WhatnotSearchParams params, RequestOptions options) {
    return call("whatnot_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Willhaben Ad. Read one willhaben ad, including its price, location, published date, description, images, and seller. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/willhaben/ad}
   */
  public ApiResponse willhabenAd(WillhabenAdParams params) {
    return willhabenAd(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/willhaben/ad} with per-request options. */
  public ApiResponse willhabenAd(WillhabenAdParams params, RequestOptions options) {
    return call("willhaben_ad", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Willhaben Search. List willhaben classifieds for a keyword or a search URL, with price, location, and the date the card publishes. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/willhaben/search}
   */
  public ApiResponse willhabenSearch(WillhabenSearchParams params) {
    return willhabenSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/willhaben/search} with per-request options. */
  public ApiResponse willhabenSearch(WillhabenSearchParams params, RequestOptions options) {
    return call("willhaben_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Worten Product. Read one Worten Portugal product from its URL. Returns the brand, the stock, the GTIN, and the printed discount. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/worten/product}
   */
  public ApiResponse wortenProduct(WortenProductParams params) {
    return wortenProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/worten/product} with per-request options. */
  public ApiResponse wortenProduct(WortenProductParams params, RequestOptions options) {
    return call("worten_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Worten Search. Search Worten Portugal by keyword or search URL. Returns the current price, the struck price, and the printed discount. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/worten/search}
   */
  public ApiResponse wortenSearch(WortenSearchParams params) {
    return wortenSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/worten/search} with per-request options. */
  public ApiResponse wortenSearch(WortenSearchParams params, RequestOptions options) {
    return call("worten_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * X Post Info (twitter). X Post Info API: fetch public tweet data (text, likes, retweets, views, media) from a status URL or tweet ID via browser rendering. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/x/post/info}
   */
  public ApiResponse xPostInfo(XPostInfoParams params) {
    return xPostInfo(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/x/post/info} with per-request options. */
  public ApiResponse xPostInfo(XPostInfoParams params, RequestOptions options) {
    return call("x_post_info", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * X Profile Info (twitter). X Profile Info API: fetch public X/Twitter profile data (bio, followers, verification, avatars) from a username or URL via browser rendering. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/x/profile/info}
   */
  public ApiResponse xProfileInfo(XProfileInfoParams params) {
    return xProfileInfo(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/x/profile/info} with per-request options. */
  public ApiResponse xProfileInfo(XProfileInfoParams params, RequestOptions options) {
    return call("x_profile_info", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Yahoo Search. Query Yahoo via API and retrieve structured organic results with country and language. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/yahoo/search}
   */
  public ApiResponse yahooSearch(YahooSearchParams params) {
    return yahooSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/yahoo/search} with per-request options. */
  public ApiResponse yahooSearch(YahooSearchParams params, RequestOptions options) {
    return call("yahoo_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Yahoo Finance Article. Read one Yahoo Finance story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/yahoofinance/article}
   */
  public ApiResponse yahoofinanceArticle(YahoofinanceArticleParams params) {
    return yahoofinanceArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/yahoofinance/article} with per-request options. */
  public ApiResponse yahoofinanceArticle(YahoofinanceArticleParams params, RequestOptions options) {
    return call("yahoofinance_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Yahoo Finance Search. List Yahoo Finance stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/yahoofinance/search}
   */
  public ApiResponse yahoofinanceSearch(YahoofinanceSearchParams params) {
    return yahoofinanceSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/yahoofinance/search} with per-request options. */
  public ApiResponse yahoofinanceSearch(YahoofinanceSearchParams params, RequestOptions options) {
    return call("yahoofinance_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Yahoo Sports Article. Read one Yahoo Sports story: headline, byline, timestamps, and paragraphs. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/yahoosports/article}
   */
  public ApiResponse yahoosportsArticle(YahoosportsArticleParams params) {
    return yahoosportsArticle(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/yahoosports/article} with per-request options. */
  public ApiResponse yahoosportsArticle(YahoosportsArticleParams params, RequestOptions options) {
    return call("yahoosports_article", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Yahoo Sports Search. List Yahoo Sports stories from the front page or a keyword. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/yahoosports/search}
   */
  public ApiResponse yahoosportsSearch(YahoosportsSearchParams params) {
    return yahoosportsSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/yahoosports/search} with per-request options. */
  public ApiResponse yahoosportsSearch(YahoosportsSearchParams params, RequestOptions options) {
    return call("yahoosports_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Yellowpages Business. Extract a full Yellow Pages business profile from a listing URL, including phone, website, categories, and ratings via browser rendering. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/yellowpages/business}
   */
  public ApiResponse yellowpagesBusiness(YellowpagesBusinessParams params) {
    return yellowpagesBusiness(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/yellowpages/business} with per-request options. */
  public ApiResponse yellowpagesBusiness(YellowpagesBusinessParams params, RequestOptions options) {
    return call("yellowpages_business", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Yellowpages Search. Search Yellow Pages businesses from a full search URL and retrieve names, phones, addresses, ratings, opening hours, and pagination via browser rendering. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/yellowpages/search}
   */
  public ApiResponse yellowpagesSearch(YellowpagesSearchParams params) {
    return yellowpagesSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/yellowpages/search} with per-request options. */
  public ApiResponse yellowpagesSearch(YellowpagesSearchParams params, RequestOptions options) {
    return call("yellowpages_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Yelp Business. Fetch a Yelp business profile from a full business URL with phone, address, website, logo, hours, and claim status. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/yelp/business}
   */
  public ApiResponse yelpBusiness(YelpBusinessParams params) {
    return yelpBusiness(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/yelp/business} with per-request options. */
  public ApiResponse yelpBusiness(YelpBusinessParams params, RequestOptions options) {
    return call("yelp_business", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Yelp Reviews. Fetch paginated Yelp reviews for a business with rating, text, author profile, reactions, and attached photos or videos. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/yelp/reviews}
   */
  public ApiResponse yelpReviews(YelpReviewsParams params) {
    return yelpReviews(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/yelp/reviews} with per-request options. */
  public ApiResponse yelpReviews(YelpReviewsParams params, RequestOptions options) {
    return call("yelp_reviews", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Yelp Search. Search Yelp by keyword and location and retrieve paginated business cards with ratings, categories, photos, and sponsored flags. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/yelp/search}
   */
  public ApiResponse yelpSearch(YelpSearchParams params) {
    return yelpSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/yelp/search} with per-request options. */
  public ApiResponse yelpSearch(YelpSearchParams params, RequestOptions options) {
    return call("yelp_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Zalando Product. Read a Zalando product page. The shop and the currency follow the URL host. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/zalando/product}
   */
  public ApiResponse zalandoProduct(ZalandoProductParams params) {
    return zalandoProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/zalando/product} with per-request options. */
  public ApiResponse zalandoProduct(ZalandoProductParams params, RequestOptions options) {
    return call("zalando_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Zalando Search. Search a Zalando country shop. region is the host suffix (at, be, bg, ch, co.uk, cz, de, dk, ee, es, fi, fr, gr, hr, hu, ie, it, lt, lu, lv, nl, no, pl, pt, ro, se, si, sk). A keyword opens that shop. A full URL keeps its host. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/zalando/search}
   */
  public ApiResponse zalandoSearch(ZalandoSearchParams params) {
    return zalandoSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/zalando/search} with per-request options. */
  public ApiResponse zalandoSearch(ZalandoSearchParams params, RequestOptions options) {
    return call("zalando_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Zap Imóveis Ad. Get a full Zap Imóveis listing by URL: price, IPTU, features, coordinates, images, and publisher (100 credits). Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/zapimoveis/ad}
   */
  public ApiResponse zapimoveisAd(ZapimoveisAdParams params) {
    return zapimoveisAd(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/zapimoveis/ad} with per-request options. */
  public ApiResponse zapimoveisAd(ZapimoveisAdParams params, RequestOptions options) {
    return call("zapimoveis_ad", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Zap Imóveis Search. Search Zap Imóveis listings by city or search URL. Returns prices, IPTU, condominium fees, rooms, and pagination (100 credits). Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/zapimoveis/search}
   */
  public ApiResponse zapimoveisSearch(ZapimoveisSearchParams params) {
    return zapimoveisSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/zapimoveis/search} with per-request options. */
  public ApiResponse zapimoveisSearch(ZapimoveisSearchParams params, RequestOptions options) {
    return call("zapimoveis_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Zazzle Product. Fetch one Zazzle product by its product URL or by a slug that ends in the numeric product id. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/zazzle/product}
   */
  public ApiResponse zazzleProduct(ZazzleProductParams params) {
    return zazzleProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/zazzle/product} with per-request options. */
  public ApiResponse zazzleProduct(ZazzleProductParams params, RequestOptions options) {
    return call("zazzle_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Zazzle Search. Search Zazzle products by keyword. page maps to the pg parameter. Prices are a number plus a display string. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/zazzle/search}
   */
  public ApiResponse zazzleSearch(ZazzleSearchParams params) {
    return zazzleSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/zazzle/search} with per-request options. */
  public ApiResponse zazzleSearch(ZazzleSearchParams params, RequestOptions options) {
    return call("zazzle_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Zillow Property. Extract full property details from a Zillow homedetails URL, including specs, photos, schools, tax history, and agent attribution. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/zillow/property}
   */
  public ApiResponse zillowProperty(ZillowPropertyParams params) {
    return zillowProperty(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/zillow/property} with per-request options. */
  public ApiResponse zillowProperty(ZillowPropertyParams params, RequestOptions options) {
    return call("zillow_property", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Zillow Search. Search Zillow listings from a search or map URL and retrieve prices, beds, baths, coordinates, and listing status. Credit cost: 300 credits per call.
   *
   * <p>{@code GET / POST /v2/zillow/search}
   */
  public ApiResponse zillowSearch(ZillowSearchParams params) {
    return zillowSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/zillow/search} with per-request options. */
  public ApiResponse zillowSearch(ZillowSearchParams params, RequestOptions options) {
    return call("zillow_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * ZonaProp Property. Read one ZonaProp listing from its URL. You get the asking price in USD or ARS, the address, and the publisher. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/zonaprop/property}
   */
  public ApiResponse zonapropProperty(ZonapropPropertyParams params) {
    return zonapropProperty(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/zonaprop/property} with per-request options. */
  public ApiResponse zonapropProperty(ZonapropPropertyParams params, RequestOptions options) {
    return call("zonaprop_property", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * ZonaProp Search. Search ZonaProp for apartments or houses in an Argentine city. Page with pagina. A few featured ads can repeat. Development projects priced 'from' are left out. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/zonaprop/search}
   */
  public ApiResponse zonapropSearch(ZonapropSearchParams params) {
    return zonapropSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/zonaprop/search} with per-request options. */
  public ApiResponse zonapropSearch(ZonapropSearchParams params, RequestOptions options) {
    return call("zonaprop_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Zoopla Property. Extract full property details from a Zoopla listing URL, including price, specs, photo gallery, EPC rating, coordinates, and agent data. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/zoopla/property}
   */
  public ApiResponse zooplaProperty(ZooplaPropertyParams params) {
    return zooplaProperty(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/zoopla/property} with per-request options. */
  public ApiResponse zooplaProperty(ZooplaPropertyParams params, RequestOptions options) {
    return call("zoopla_property", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Zoopla Search. Search Zoopla listings from a search URL and retrieve prices, specs, photos, agency info, and pagination. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/zoopla/search}
   */
  public ApiResponse zooplaSearch(ZooplaSearchParams params) {
    return zooplaSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/zoopla/search} with per-request options. */
  public ApiResponse zooplaSearch(ZooplaSearchParams params, RequestOptions options) {
    return call("zoopla_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Zooplus Product. Read one Zooplus product by id or URL, in the region of that shop. Variants keep their own price and EAN. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/zooplus/product}
   */
  public ApiResponse zooplusProduct(ZooplusProductParams params) {
    return zooplusProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/zooplus/product} with per-request options. */
  public ApiResponse zooplusProduct(ZooplusProductParams params, RequestOptions options) {
    return call("zooplus_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Zooplus Search. Search a Zooplus country shop by keyword. Region defaults to France. Page through food, litter, and accessory cards with local prices. Credit cost: 100 credits per call.
   *
   * <p>{@code GET / POST /v2/zooplus/search}
   */
  public ApiResponse zooplusSearch(ZooplusSearchParams params) {
    return zooplusSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/zooplus/search} with per-request options. */
  public ApiResponse zooplusSearch(ZooplusSearchParams params, RequestOptions options) {
    return call("zooplus_search", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Zoro Product. Get a Zoro product page: title, brand, USD price, Zoro number, manufacturer number, images, and specifications. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/zoro/product}
   */
  public ApiResponse zoroProduct(ZoroProductParams params) {
    return zoroProduct(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/zoro/product} with per-request options. */
  public ApiResponse zoroProduct(ZoroProductParams params, RequestOptions options) {
    return call("zoro_product", params == null ? Map.of() : params.toMap(), options);
  }

  /**
   * Zoro Search. Search Zoro by keyword or category URL. Returns product cards with USD price, brand, Zoro number, and pagination. Credit cost: 200 credits per call.
   *
   * <p>{@code GET / POST /v2/zoro/search}
   */
  public ApiResponse zoroSearch(ZoroSearchParams params) {
    return zoroSearch(params, RequestOptions.defaults());
  }

  /** {@code GET / POST /v2/zoro/search} with per-request options. */
  public ApiResponse zoroSearch(ZoroSearchParams params, RequestOptions options) {
    return call("zoro_search", params == null ? Map.of() : params.toMap(), options);
  }

  private ApiResponse call(String name, Map<String, Object> params, RequestOptions options) {
    Endpoints.Endpoint endpoint = Endpoints.ALL.get(name);
    RequestOptions opts = options == null ? RequestOptions.defaults() : options;
    String method = opts.method() == null ? endpoint.methods().get(0) : opts.method();
    if (!endpoint.methods().contains(method)) {
      throw new PiloterrConfigurationException(
          endpoint.path() + " supports " + String.join(", ", endpoint.methods()) + ", not " + method + ".");
    }
    for (String required : endpoint.required()) {
      if (params.get(required) == null) {
        throw new PiloterrSerializationException("The \"" + required + "\" parameter is required.", required);
      }
    }
    return send(method, endpoint.path(), params, opts, endpoint.json());
  }

  private ApiResponse send(
      String method, String path, Map<String, ?> params, RequestOptions options, boolean expectJson) {
    if (!"GET".equals(method) && !"POST".equals(method)) {
      throw new PiloterrConfigurationException("Unsupported HTTP method: " + method + ".");
    }
    if (path == null || !path.startsWith("/")) {
      throw new PiloterrConfigurationException("The request path must start with \"/\".");
    }
    RequestOptions opts = options == null ? RequestOptions.defaults() : options;
    Serialization.Serialized serialized = Serialization.serialize(method, path, params);
    String url = baseUrl + serialized.path() + (serialized.query().isEmpty() ? "" : "?" + serialized.query());

    Map<String, String> requestHeaders = new LinkedHashMap<>();
    requestHeaders.put("Accept", "application/json, */*;q=0.8");
    requestHeaders.put("User-Agent", "piloterr-java/" + VERSION);
    requestHeaders.putAll(headers);
    requestHeaders.putAll(opts.headers());
    requestHeaders.put("x-api-key", apiKey);
    byte[] body = null;
    if (serialized.body() != null) {
      requestHeaders.put("Content-Type", "application/json");
      body = Serialization.toJson(serialized.body());
    }
    Duration requestTimeout = opts.timeout() != null ? opts.timeout() : timeout;

    int retries = opts.maxRetries() != null ? Math.max(opts.maxRetries(), 0) : maxRetries;
    RawResponse raw;
    for (int attempt = 0; ; attempt++) {
      String retryAfter = null;
      try {
        raw = transport.send(new PiloterrTransport.Request(method, URI.create(url), requestHeaders, body, requestTimeout));
        if (raw.status() >= 200 && raw.status() <= 299) {
          break;
        }
        if (attempt >= retries || !isRetryable(raw)) {
          throw apiException(raw);
        }
        List<String> values = raw.headers().get("retry-after");
        retryAfter = values == null || values.isEmpty() ? null : values.get(0);
      } catch (HttpTimeoutException e) {
        throw new PiloterrTransportException("Piloterr request timed out.", e);
      } catch (IOException e) {
        if (attempt >= retries) {
          throw new PiloterrTransportException("Piloterr request failed before an HTTP response was received.", e);
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new PiloterrTransportException("Piloterr request was interrupted.", e);
      }
      pause(retryDelay(attempt, retryAfter));
    }
    ApiResponse response = new ApiResponse(raw);
    if (response.isJson()) {
      try {
        response.json();
      } catch (PiloterrResponseDecodingException e) {
        throw new PiloterrResponseDecodingException(
            "Piloterr returned a successful JSON response that could not be decoded.", raw, e);
      }
    } else if (expectJson) {
      throw new PiloterrResponseDecodingException(
          "Piloterr returned a successful non-JSON response for a JSON operation.", raw, null);
    }
    return response;
  }

  /**
   * Server errors and plan rate limits are retried. The API reports rate limits as 401 (or 429) with a "Rate limit
   * exceeded" message; per-key quotas ("...: quota daily") do not reset within seconds.
   */
  private static boolean isRetryable(RawResponse raw) {
    if (RETRYABLE_STATUSES.contains(raw.status())) {
      return true;
    }
    if (raw.status() != 401 && raw.status() != 429) {
      return false;
    }
    String error = apiException(raw).errorMessage();
    String message = error == null ? "" : error.toLowerCase(Locale.ROOT);
    if (message.contains("quota")) {
      return false;
    }
    return message.contains("rate limit") || (raw.status() == 429 && message.isEmpty());
  }

  private Duration retryDelay(int attempt, String retryAfter) {
    if (retryAfter != null) {
      try {
        double seconds = Double.parseDouble(retryAfter.trim());
        if (seconds >= 0) {
          return Duration.ofMillis((long) (Math.min(seconds, 60) * 1000));
        }
      } catch (NumberFormatException e) {
        // An HTTP date: fall back to exponential backoff.
      }
    }
    double millis = retryDelay.toMillis() * Math.pow(RETRY_BACKOFF_FACTOR, attempt);
    return Duration.ofMillis((long) Math.min(millis, MAX_RETRY_DELAY.toMillis()));
  }

  private static void pause(Duration delay) {
    try {
      Thread.sleep(delay.toMillis());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new PiloterrTransportException("Piloterr request was interrupted while waiting to retry.", e);
    }
  }

  /**
   * Runs {@code task} for every item on {@code concurrency} threads and returns one {@link BatchResult} per
   * item, in input order. A failing item never stops the others; the client is thread-safe.
   *
   * <pre>{@code
   * List<BatchResult<ApiResponse>> results = client.batch(ids, 5, id -> client.someEndpoint(...));
   * }</pre>
   */
  public <I, T> List<BatchResult<T>> batch(Collection<? extends I> items, int concurrency, Function<? super I, ? extends T> task) {
    if (concurrency < 1) {
      throw new PiloterrConfigurationException("concurrency must be a positive integer.");
    }
    List<I> list = new ArrayList<>(items);
    if (list.isEmpty()) {
      return List.of();
    }
    ExecutorService pool = Executors.newFixedThreadPool(Math.min(concurrency, list.size()), runnable -> {
      Thread thread = new Thread(runnable, "piloterr-batch");
      thread.setDaemon(true);
      return thread;
    });
    try {
      List<Future<T>> futures = new ArrayList<>(list.size());
      for (I item : list) {
        futures.add(pool.submit(() -> task.apply(item)));
      }
      List<BatchResult<T>> results = new ArrayList<>(list.size());
      for (int i = 0; i < futures.size(); i++) {
        try {
          results.add(new BatchResult<>(i, futures.get(i).get(), null));
        } catch (ExecutionException e) {
          results.add(new BatchResult<>(i, null, e.getCause()));
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new PiloterrTransportException("batch was interrupted.", e);
        }
      }
      return results;
    } finally {
      pool.shutdownNow();
    }
  }

  /** {@link #batch(Collection, int, Function)} with {@link #DEFAULT_CONCURRENCY} threads. */
  public <I, T> List<BatchResult<T>> batch(Collection<? extends I> items, Function<? super I, ? extends T> task) {
    return batch(items, DEFAULT_CONCURRENCY, task);
  }

  private static PiloterrApiException apiException(RawResponse raw) {
    JsonNode body = null;
    String message = null;
    try {
      body = Serialization.MAPPER.readTree(raw.body());
    } catch (IOException e) {
      body = null;
    }
    if (body != null && body.isObject()) {
      for (String key : ERROR_MESSAGE_KEYS) {
        JsonNode value = body.get(key);
        if (value != null && value.isTextual() && !value.asText().isEmpty()) {
          message = value.asText();
          break;
        }
      }
    }
    return new PiloterrApiException(raw, body, message);
  }

  /** Builder for {@link PiloterrClient}. */
  public static final class Builder {
    private String apiKey = System.getenv(API_KEY_ENVIRONMENT_VARIABLE);
    private String baseUrl = DEFAULT_BASE_URL;
    private Duration timeout = DEFAULT_TIMEOUT;
    private final Map<String, String> headers = new LinkedHashMap<>();
    private PiloterrTransport transport;
    private int maxRetries = MAX_RETRIES;
    private Duration retryDelay = DEFAULT_RETRY_DELAY;

    private Builder() {}

    /** Retries after a network error or a 408/429/5xx response; 0 disables retries. Default 3. */
    public Builder maxRetries(int maxRetries) {
      this.maxRetries = maxRetries;
      return this;
    }

    /** Delay before the first retry, growing 1.5x per retry. Default 1 second. */
    public Builder retryDelay(Duration retryDelay) {
      this.retryDelay = retryDelay;
      return this;
    }

    /** API key sent in the {@code x-api-key} header. */
    public Builder apiKey(String apiKey) {
      this.apiKey = apiKey;
      return this;
    }

    /** API origin, for tests or proxies. */
    public Builder baseUrl(String baseUrl) {
      this.baseUrl = Objects.requireNonNull(baseUrl, "baseUrl");
      return this;
    }

    /** Client-side deadline per request; null disables it. */
    public Builder timeout(Duration timeout) {
      this.timeout = timeout;
      return this;
    }

    /** Header sent with every request. */
    public Builder header(String name, String value) {
      headers.put(name, value);
      return this;
    }

    /** Custom transport; defaults to {@link java.net.http.HttpClient} without redirects. */
    public Builder transport(PiloterrTransport transport) {
      this.transport = transport;
      return this;
    }

    /** Validates the configuration and creates the client. */
    public PiloterrClient build() {
      return new PiloterrClient(this);
    }
  }
}
