package com.piloterr.params;

import com.piloterr.PiloterrParams;
import com.piloterr.PiloterrSerializationException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Parameters for {@code GET / POST /v2/lego/product}.
 *
 * <p>Generated from the Piloterr OpenAPI document. Do not edit by hand.
 */
public final class LegoProductParams implements PiloterrParams {
  private final Map<String, Object> values;

  private LegoProductParams(Map<String, Object> values) {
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

  /** Builder for {@link LegoProductParams}. */
  public static final class Builder {
    private final Map<String, Object> values = new LinkedHashMap<>();

    private Builder() {}

    /** Required. Product URL on a kept locale, a slug such as taj-mahal-21056, or a set number such as 21056. */
    public Builder query(String value) {
      values.put("query", value);
      return this;
    }

    /** Shop locale when query is a slug or a set number. One of: cs-cz, da-dk, de-at, de-ch, de-de, de-lu, en-at, en-au, en-be, en-ca, en-ch, en-cz, en-de, en-dk, en-ee, en-es, en-fi, en-fr, en-gb, en-gr, en-hu, en-ie, en-it, en-lt, en-lu, en-lv, en-mx, en-my, en-nl, en-no, en-nz, en-pl, en-pt, en-se, en-… Default: "fr-fr". */
    public Builder region(String value) {
      values.put("region", value);
      return this;
    }

    /** Return the rendered page HTML instead of the parsed product. Default: false. */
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

    /** Validates required parameters and returns the immutable {@link LegoProductParams}. */
    public LegoProductParams build() {
      if (values.get("query") == null) {
        throw new PiloterrSerializationException("The \"query\" parameter is required.", "query");
      }
      return new LegoProductParams(java.util.Collections.unmodifiableMap(new LinkedHashMap<>(values)));
    }
  }
}
