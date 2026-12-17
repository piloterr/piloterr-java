package com.piloterr.params;

import com.piloterr.PiloterrParams;
import com.piloterr.PiloterrSerializationException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Parameters for {@code GET / POST /v2/zalando/search}.
 *
 * <p>Generated from the Piloterr OpenAPI document. Do not edit by hand.
 */
public final class ZalandoSearchParams implements PiloterrParams {
  private final Map<String, Object> values;

  private ZalandoSearchParams(Map<String, Object> values) {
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

  /** Builder for {@link ZalandoSearchParams}. */
  public static final class Builder {
    private final Map<String, Object> values = new LinkedHashMap<>();

    private Builder() {}

    /** Required. Keyword or Zalando catalogue URL. A keyword is searched on the region shop. A full URL keeps its host. .co.uk /catalogue/ is read as /catalog/. */
    public Builder query(String value) {
      values.put("query", value);
      return this;
    }

    /** Host suffix of the Zalando shop. A keyword opens www.zalando.{region} on that shop's catalogue path. A full URL keeps its host. One of at, be, bg, ch, co.uk, cz, de, dk, ee, es, fi, fr, gr, hr, hu, ie, it, lt, lu, lv, nl, no, pl, pt, ro, se, si, sk. Default: "fr". */
    public Builder region(String value) {
      values.put("region", value);
      return this;
    }

    /** Page number, starting at 1. Sent as p. */
    public Builder page(Number value) {
      values.put("page", value);
      return this;
    }

    /** Return the page HTML instead of the parsed results. Default: false. */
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

    /** Validates required parameters and returns the immutable {@link ZalandoSearchParams}. */
    public ZalandoSearchParams build() {
      if (values.get("query") == null) {
        throw new PiloterrSerializationException("The \"query\" parameter is required.", "query");
      }
      return new ZalandoSearchParams(java.util.Collections.unmodifiableMap(new LinkedHashMap<>(values)));
    }
  }
}
