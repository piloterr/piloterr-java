package com.piloterr.params;

import com.piloterr.PiloterrParams;
import com.piloterr.PiloterrSerializationException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Parameters for {@code GET / POST /v2/chrono24/search}.
 *
 * <p>Generated from the Piloterr OpenAPI document. Do not edit by hand.
 */
public final class Chrono24SearchParams implements PiloterrParams {
  private final Map<String, Object> values;

  private Chrono24SearchParams(Map<String, Object> values) {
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

  /** Builder for {@link Chrono24SearchParams}. */
  public static final class Builder {
    private final Map<String, Object> values = new LinkedHashMap<>();

    private Builder() {}

    /** Keyword. */
    public Builder query(String value) {
      values.put("query", value);
      return this;
    }

    /** Page, starting at 1. Default: 1. */
    public Builder page(Number value) {
      values.put("page", value);
      return this;
    }

    /** 30, 60, or 120. Default: 60. */
    public Builder pageSize(Number value) {
      values.put("page_size", value);
      return this;
    }

    /** relevance, price_asc, price_desc, age_desc, or age_asc. Default: "relevance". */
    public Builder sortBy(String value) {
      values.put("sort_by", value);
      return this;
    }

    /** USD, EUR, or GBP. Default: "USD". */
    public Builder currency(String value) {
      values.put("currency", value);
      return this;
    }

    /** Chrono24 locale, for example en_US or fr_FR. Default: "en_US". */
    public Builder language(String value) {
      values.put("language", value);
      return this;
    }

    /** Maximum listing age in days. 0 means no limit. Default: 0. */
    public Builder maxAgeInDays(Number value) {
      values.put("max_age_in_days", value);
      return this;
    }

    /** Brand label or id. Comma-separated for several. */
    public Builder manufacturer(String value) {
      values.put("manufacturer", value);
      return this;
    }

    /** Model label or id. Submariner sends ids 1 and 838. */
    public Builder model(String value) {
      values.put("model", value);
      return this;
    }

    /** Reference added to the keyword. */
    public Builder referenceNumber(String value) {
      values.put("reference_number", value);
      return this;
    }

    /** Case material label or id. */
    public Builder caseMaterial(String value) {
      values.put("case_material", value);
      return this;
    }

    /** Case diameter label or id. */
    public Builder caseDiameter(String value) {
      values.put("case_diameter", value);
      return this;
    }

    /** Dial color label or id. */
    public Builder dialColor(String value) {
      values.put("dial_color", value);
      return this;
    }

    /** Bracelet material label or id. */
    public Builder braceletMaterial(String value) {
      values.put("bracelet_material", value);
      return this;
    }

    /** Bracelet color label or id. */
    public Builder braceletColor(String value) {
      values.put("bracelet_color", value);
      return this;
    }

    /** Clasp material label or id. */
    public Builder claspMaterial(String value) {
      values.put("clasp_material", value);
      return this;
    }

    /** Style label or id. */
    public Builder styles(String value) {
      values.put("styles", value);
      return this;
    }

    /** Other attribute label or id. */
    public Builder otherAttributes(String value) {
      values.put("other_attributes", value);
      return this;
    }

    /** Specials label or id. */
    public Builder specials(String value) {
      values.put("specials", value);
      return this;
    }

    /** used or new, or the Chrono24 id. */
    public Builder usedOrNew(String value) {
      values.put("used_or_new", value);
      return this;
    }

    /** Year, or several years separated by commas. */
    public Builder year(String value) {
      values.put("year", value);
      return this;
    }

    /** Seller country code or label. */
    public Builder country(String value) {
      values.put("country", value);
      return this;
    }

    /** Minimum price in the selected currency. */
    public Builder priceFrom(String value) {
      values.put("price_from", value);
      return this;
    }

    /** Maximum price in the selected currency. */
    public Builder priceTo(String value) {
      values.put("price_to", value);
      return this;
    }

    /** Return the rendered HTML instead of the parsed object. Default: false. */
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

    /** Validates required parameters and returns the immutable {@link Chrono24SearchParams}. */
    public Chrono24SearchParams build() {
      return new Chrono24SearchParams(java.util.Collections.unmodifiableMap(new LinkedHashMap<>(values)));
    }
  }
}
