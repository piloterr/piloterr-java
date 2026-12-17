package com.piloterr.params;

import com.piloterr.PiloterrParams;
import com.piloterr.PiloterrSerializationException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Parameters for {@code GET / POST /v2/joybuy/product}.
 *
 * <p>Generated from the Piloterr OpenAPI document. Do not edit by hand.
 */
public final class JoybuyProductParams implements PiloterrParams {
  private final Map<String, Object> values;

  private JoybuyProductParams(Map<String, Object> values) {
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

  /** Builder for {@link JoybuyProductParams}. */
  public static final class Builder {
    private final Map<String, Object> values = new LinkedHashMap<>();

    private Builder() {}

    /** Required. Product URL (/dp/{sku} or /dp/{slug}/{sku}) or a numeric SKU. A search URL returns 400. A bare SKU uses region (default fr). m.joybuy.* is read as www.joybuy.*. */
    public Builder query(String value) {
      values.put("query", value);
      return this;
    }

    /** Storefront when query is a bare SKU: fr (default), de, nl, be, lu, uk or gb. be and lu both use www.joybuy.nl. Ignored when query is a URL. Any other value returns 400. */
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

    /** Validates required parameters and returns the immutable {@link JoybuyProductParams}. */
    public JoybuyProductParams build() {
      if (values.get("query") == null) {
        throw new PiloterrSerializationException("The \"query\" parameter is required.", "query");
      }
      return new JoybuyProductParams(java.util.Collections.unmodifiableMap(new LinkedHashMap<>(values)));
    }
  }
}
