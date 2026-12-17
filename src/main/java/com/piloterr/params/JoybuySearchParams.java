package com.piloterr.params;

import com.piloterr.PiloterrParams;
import com.piloterr.PiloterrSerializationException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Parameters for {@code GET / POST /v2/joybuy/search}.
 *
 * <p>Generated from the Piloterr OpenAPI document. Do not edit by hand.
 */
public final class JoybuySearchParams implements PiloterrParams {
  private final Map<String, Object> values;

  private JoybuySearchParams(Map<String, Object> values) {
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

  /** Builder for {@link JoybuySearchParams}. */
  public static final class Builder {
    private final Map<String, Object> values = new LinkedHashMap<>();

    private Builder() {}

    /** Required. Keyword, or a full Joybuy search URL (/s?k=). A product URL returns 400. A keyword is searched on region (default fr). A full URL selects its own host and region is ignored. URL-encode this value when it contains ? or &amp;, or send it in a POST JSON body. Unencoded, everything after the first &amp; is dro… */
    public Builder query(String value) {
      values.put("query", value);
      return this;
    }

    /** Page number, from 1. Overrides a page already present in the search URL. Omit it to keep the URL page, or to request page 1 for a keyword. */
    public Builder page(Number value) {
      values.put("page", value);
      return this;
    }

    /** Storefront for a keyword: fr (default), de, nl, be, lu, uk or gb. be and lu both use www.joybuy.nl. gb is the same storefront as uk. Ignored when query is a full URL. Any other value returns 400. */
    public Builder region(String value) {
      values.put("region", value);
      return this;
    }

    /** When true, returns { "result": "&lt;html&gt;" } instead of the parsed JSON. Default false. */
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

    /** Validates required parameters and returns the immutable {@link JoybuySearchParams}. */
    public JoybuySearchParams build() {
      if (values.get("query") == null) {
        throw new PiloterrSerializationException("The \"query\" parameter is required.", "query");
      }
      return new JoybuySearchParams(java.util.Collections.unmodifiableMap(new LinkedHashMap<>(values)));
    }
  }
}
