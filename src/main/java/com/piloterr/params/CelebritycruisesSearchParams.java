package com.piloterr.params;

import com.piloterr.PiloterrParams;
import com.piloterr.PiloterrSerializationException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Parameters for {@code GET / POST /v2/celebritycruises/search}.
 *
 * <p>Generated from the Piloterr OpenAPI document. Do not edit by hand.
 */
public final class CelebritycruisesSearchParams implements PiloterrParams {
  private final Map<String, Object> values;

  private CelebritycruisesSearchParams(Map<String, Object> values) {
    this.values = values;
  }

  /** Returns a new builder. */
  public static Builder builder() {
    return new Builder();
  }

  @Override
  public Map<String, Object> toMap() {
    return values;
  }

  /** Builder for {@link CelebritycruisesSearchParams}. */
  public static final class Builder {
    private final Map<String, Object> values = new LinkedHashMap<>();

    private Builder() {}

    /** Required. A Celebrity Cruises listing URL, or a filter such as destination:CARIB. Empty returns 400. A URL on another host returns 400. A keyword such as Bahamas keeps only cards whose title, ship, departure port, or ports mention that word. The listing page itself ignores search=. */
    public Builder query(String value) {
      values.put("query", value);
      return this;
    }

    /** Result page. The listing renders the first batch, so 1 is the only page that returns sailings. Any other positive page returns 404. Zero or a negative value returns 400. */
    public Builder page(Number value) {
      values.put("page", value);
      return this;
    }

    /** Market for the listing. en_US is the United States listing and the default. en_AU, en_CA, en_GB, en_IE, and nl_NL switch country and currency on www.celebritycruises.com. An unknown value returns 400. A URL that already sets country, or a path such as /aus/en/cruises, is left as given. Default: "en_US". */
    public Builder locale(String value) {
      values.put("locale", value);
      return this;
    }

    /** Return the rendered HTML instead of the parsed sailings. */
    public Builder returnPageSource(Boolean value) {
      values.put("return_page_source", value);
      return this;
    }

    /** Comma-separated list of fields to keep in the response, with dot notation for nested fields (e.g. name,location.city). Does not change the credit cost. */
    public Builder fields(String value) {
      values.put("fields", value);
      return this;
    }

    /** Process the request asynchronously: the response is a job_id to poll on /v1/jobs/{id} (see waitForJob). Default: false. */
    public Builder isAsync(Boolean value) {
      values.put("is_async", value);
      return this;
    }

    /** Return HTTP 200 even when an error occurs; the error is then in the response body. Default: false. */
    public Builder softFail(Boolean value) {
      values.put("soft_fail", value);
      return this;
    }

    /** Validates required parameters and returns the immutable {@link CelebritycruisesSearchParams}. */
    public CelebritycruisesSearchParams build() {
      if (values.get("query") == null) {
        throw new PiloterrSerializationException("The \"query\" parameter is required.", "query");
      }
      return new CelebritycruisesSearchParams(java.util.Collections.unmodifiableMap(new LinkedHashMap<>(values)));
    }
  }
}
