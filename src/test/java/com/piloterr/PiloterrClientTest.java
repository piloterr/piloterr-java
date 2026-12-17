package com.piloterr;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.piloterr.params.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

class PiloterrClientTest {
  private static final ObjectMapper MAPPER = new ObjectMapper();

  static final class Recording implements PiloterrTransport {
    final List<Request> requests = new ArrayList<>();
    Function<Request, RawResponse> responder = request -> json(200, "{\"ok\":true}");

    @Override
    public RawResponse send(Request request) throws IOException {
      requests.add(request);
      return responder.apply(request);
    }
  }

  static RawResponse json(int status, String body) {
    return new RawResponse(
        status, Map.of("content-type", List.of("application/json; charset=utf-8")), body.getBytes(StandardCharsets.UTF_8));
  }

  private final Recording transport = new Recording();
  private final PiloterrClient client =
      PiloterrClient.builder().apiKey("test-key").transport(transport).retryDelay(java.time.Duration.ofMillis(1)).build();

  @Test
  void requiresApiKey() {
    assertThrows(PiloterrConfigurationException.class, () -> PiloterrClient.builder().apiKey(null).build());
    assertThrows(PiloterrConfigurationException.class, () -> PiloterrClient.builder().apiKey("   ").build());
    assertThrows(
        PiloterrConfigurationException.class,
        () -> PiloterrClient.builder().apiKey("k").baseUrl("ftp://example.test").build());
  }

  @Test
  void featuredOperation() throws IOException {
    transport.responder = request -> json(200, "{\"hello\":\"world\"}");
    ApiResponse response = client.amazonProduct(AmazonProductParams.builder().query("B09DFCB66S").build());
    assertEquals("world", response.json().get("hello").asText());
    PiloterrTransport.Request request = transport.requests.get(0);
    assertEquals("GET", request.method());
    assertEquals("https://api.piloterr.com/v2/amazon/product", request.uri().toString().split("\\?")[0]);
    assertEquals("test-key", request.headers().get("x-api-key"));
    assertTrue(request.headers().get("User-Agent").startsWith("piloterr-java/"));
  }

  @Test
  void querySerialization() {
    PiloterrClient local = PiloterrClient.builder().apiKey("k").baseUrl("https://example.test/").transport(transport).build();
    Map<String, Object> params = new LinkedHashMap<>();
    params.put("text", "a b&c");
    params.put("flag", false);
    params.put("count", 0);
    params.put("ratio", 1.5);
    params.put("whole", 2.0);
    params.put("list", List.of("x", "y"));
    params.put("nothing", null);
    local.request("GET", "/v1/anything", params);
    assertEquals(
        "https://example.test/v1/anything?text=a%20b%26c&flag=false&count=0&ratio=1.5&whole=2&list=x&list=y",
        transport.requests.get(0).uri().toString());
  }

  @Test
  void postSendsJsonBody() throws IOException {
    Map<String, Object> params = new LinkedHashMap<>();
    params.put("query", "x");
    params.put("page", 2);
    params.put("gone", null);
    client.request("POST", "/v1/anything", params);
    PiloterrTransport.Request request = transport.requests.get(0);
    assertEquals("POST", request.method());
    assertEquals("application/json", request.headers().get("Content-Type"));
    assertEquals(MAPPER.readTree("{\"query\":\"x\",\"page\":2}"), MAPPER.readTree(request.body()));
    assertEquals(null, request.uri().getRawQuery());
  }

  @Test
  void postKeepsGlobalParametersInQuery() throws IOException {
    Map<String, Object> params = new LinkedHashMap<>();
    params.put("query", "x");
    params.put("is_async", true);
    params.put("fields", "a");
    client.request("POST", "/v1/anything", params);
    PiloterrTransport.Request request = transport.requests.get(0);
    assertEquals(MAPPER.readTree("{\"query\":\"x\"}"), MAPPER.readTree(request.body()));
    assertEquals("fields=a&is_async=true", request.uri().getRawQuery());
  }

  @Test
  void pathParameters() {
    client.request("GET", "/v1/items/{id}", Map.of("id", "a/b c"));
    assertEquals("https://api.piloterr.com/v1/items/a%2Fb%20c", transport.requests.get(0).uri().toString());
    assertThrows(PiloterrSerializationException.class, () -> client.request("GET", "/v1/items/{id}", Map.of()));
  }

  @Test
  void requiredParameters() {
    assertThrows(PiloterrSerializationException.class, () -> AmazonProductParams.builder().build());
    assertTrue(transport.requests.isEmpty());
  }

  @Test
  void unsupportedMethod() {
    assertThrows(
        PiloterrConfigurationException.class,
        () -> client.finderChewyProducts(FinderChewyProductsParams.builder().build(), RequestOptions.method("POST")));
  }

  @Test
  void dualOperationCanUsePost() throws IOException {
    client.abcnetauArticle(AbcnetauArticleParams.builder().query("https://www.abc.net.au/news/2026-12-06/nsw-we-are-one-hanukkah-event-honour-bondi-terror-attack-victims/107467442").build(), RequestOptions.method("POST"));
    PiloterrTransport.Request request = transport.requests.get(0);
    assertEquals("POST", request.method());
    assertEquals(null, request.uri().getRawQuery());
    assertTrue(MAPPER.readTree(request.body()).isObject());
  }

  @Test
  void everyEndpoint() throws Exception {
    Map<String, Runnable> calls = new LinkedHashMap<>();
    calls.put("abcnetau_article", () -> client.abcnetauArticle(AbcnetauArticleParams.builder().query("https://www.abc.net.au/news/2026-12-06/nsw-we-are-one-hanukkah-event-honour-bondi-terror-attack-victims/107467442").build()));
    calls.put("abcnetau_search", () -> client.abcnetauSearch(AbcnetauSearchParams.builder().build()));
    calls.put("aboutyou_product", () -> client.aboutyouProduct(AboutyouProductParams.builder().query("test").build()));
    calls.put("aboutyou_search", () -> client.aboutyouSearch(AboutyouSearchParams.builder().query("suede bloom").build()));
    calls.put("action_product", () -> client.actionProduct(ActionProductParams.builder().query("3216159").build()));
    calls.put("action_search", () -> client.actionSearch(ActionSearchParams.builder().query("meuble").build()));
    calls.put("actuenvironnement_article", () -> client.actuenvironnementArticle(ActuenvironnementArticleParams.builder().query("https://www.actu-environnement.com/dossier-actu/dossier-actu-scenario-energie-RTE-ademe-Negawatt-137").build()));
    calls.put("actuenvironnement_search", () -> client.actuenvironnementSearch(ActuenvironnementSearchParams.builder().build()));
    calls.put("adidas_product", () -> client.adidasProduct(AdidasProductParams.builder().query("test").build()));
    calls.put("adidas_search", () -> client.adidasSearch(AdidasSearchParams.builder().query("test").build()));
    calls.put("aeromotors_product", () -> client.aeromotorsProduct(AeromotorsProductParams.builder().query("https://aeromotors.fi/tuote/2990402/80303-fae").build()));
    calls.put("aeromotors_search", () -> client.aeromotorsSearch(AeromotorsSearchParams.builder().query("bosch").build()));
    calls.put("aida_search", () -> client.aidaSearch(AidaSearchParams.builder().build()));
    calls.put("aldi_product", () -> client.aldiProduct(AldiProductParams.builder().query("fiches-produits/filets-danchois-marines-6806.html").build()));
    calls.put("aldi_search", () -> client.aldiSearch(AldiSearchParams.builder().query("produits/viande-poisson/poisson-crustace.html").build()));
    calls.put("alibaba_product", () -> client.alibabaProduct(AlibabaProductParams.builder().query("https://www.alibaba.com/product-detail/Custom-Neon-Light-Acrylic-Neon-Sign_1601175379813.html").build()));
    calls.put("alibaba_search", () -> client.alibabaSearch(AlibabaSearchParams.builder().query("neon").build()));
    calls.put("aliexpress_product", () -> client.aliexpressProduct(AliexpressProductParams.builder().query("https://www.aliexpress.com/item/1005009517624640.html").build()));
    calls.put("aliexpress_product_reviews", () -> client.aliexpressProductReviews(AliexpressProductReviewsParams.builder().query("1005001388303149").build()));
    calls.put("aliexpress_search", () -> client.aliexpressSearch(AliexpressSearchParams.builder().query("meta").build()));
    calls.put("aliexpress_store_product", () -> client.aliexpressStoreProduct(AliexpressStoreProductParams.builder().query("https://www.aliexpress.com/store/1101705614").build()));
    calls.put("aljazeera_article", () -> client.aljazeeraArticle(AljazeeraArticleParams.builder().query("https://www.aljazeera.com/news/2026/12/6/israel-kills-fifth-hamas-chief-highlighting-gazas-ceasefire-trap-zone").build()));
    calls.put("aljazeera_search", () -> client.aljazeeraSearch(AljazeeraSearchParams.builder().build()));
    calls.put("allegro_product", () -> client.allegroProduct(AllegroProductParams.builder().query("https://allegro.pl/produkt/slug-uuid?offerId=123").build()));
    calls.put("allegro_search", () -> client.allegroSearch(AllegroSearchParams.builder().query("mufowa").build()));
    calls.put("almonitor_article", () -> client.almonitorArticle(AlmonitorArticleParams.builder().query("https://www.al-monitor.com/originals/2026/12/lebanons-aoun-warns-against-escalation-after-pro-hezbollah-protests").build()));
    calls.put("almonitor_search", () -> client.almonitorSearch(AlmonitorSearchParams.builder().build()));
    calls.put("amazon_product", () -> client.amazonProduct(AmazonProductParams.builder().query("B09DFCB66S").build()));
    calls.put("amazon_product_offer", () -> client.amazonProductOffer(AmazonProductOfferParams.builder().query("B093C9B1HK").build()));
    calls.put("amazon_search", () -> client.amazonSearch(AmazonSearchParams.builder().query("playstation 5").build()));
    calls.put("apartments_property", () -> client.apartmentsProperty(ApartmentsPropertyParams.builder().query("https://www.apartments.com/141-e-33rd-st-new-york-ny-unit-si-fl16-id43/p6b4mes/").build()));
    calls.put("apartments_search", () -> client.apartmentsSearch(ApartmentsSearchParams.builder().query("https://www.apartments.com/new-york-ny/3").build()));
    calls.put("apotea_product", () -> client.apoteaProduct(ApoteaProductParams.builder().query("https://www.apotea.se/alvedon-filmdragerad-tablett-500-mg-20-st").build()));
    calls.put("apotea_search", () -> client.apoteaSearch(ApoteaSearchParams.builder().query("alvedon").build()));
    calls.put("argenprop_property", () -> client.argenpropProperty(ArgenpropPropertyParams.builder().query("https://www.argenprop.com/departamento-en-venta-en-palermo-chico-5-ambientes--20724993").build()));
    calls.put("argenprop_search", () -> client.argenpropSearch(ArgenpropSearchParams.builder().query("palermo").build()));
    calls.put("argos_product", () -> client.argosProduct(ArgosProductParams.builder().query("test").build()));
    calls.put("argos_search", () -> client.argosSearch(ArgosSearchParams.builder().query("laptop").build()));
    calls.put("arstechnica_article", () -> client.arstechnicaArticle(ArstechnicaArticleParams.builder().query("https://arstechnica.com/gaming/2026/12/steams-canceled-next-fest-leaves-indie-developers-scrambling-to-survive/").build()));
    calls.put("arstechnica_search", () -> client.arstechnicaSearch(ArstechnicaSearchParams.builder().build()));
    calls.put("arxiv_paper", () -> client.arxivPaper(ArxivPaperParams.builder().query("2201.00978 or https://arxiv.org/abs/cond-mat/0011267v1.").build()));
    calls.put("arxiv_search", () -> client.arxivSearch(ArxivSearchParams.builder().query("electron. A paper URL such as https://arxiv.org/abs/2201.00978 returns 400.").build()));
    calls.put("asahi_article", () -> client.asahiArticle(AsahiArticleParams.builder().query("https://www.asahi.com/articles/ASVD64FKXVD6UTFL00PM.html").build()));
    calls.put("asahi_search", () -> client.asahiSearch(AsahiSearchParams.builder().build()));
    calls.put("asos_product", () -> client.asosProduct(AsosProductParams.builder().query("test").build()));
    calls.put("asos_search", () -> client.asosSearch(AsosSearchParams.builder().query("test").build()));
    calls.put("auchan_product", () -> client.auchanProduct(AuchanProductParams.builder().query("https://www.auchan.fr/charles-alice-specialite-pommes-mangues-sans-sucres-ajoutes/pr-C1177497").build()));
    calls.put("auchan_search", () -> client.auchanSearch(AuchanSearchParams.builder().query("pomme").build()));
    calls.put("autoblog_article", () -> client.autoblogArticle(AutoblogArticleParams.builder().query("https://www.autoblog.com/news/nissans-private-car-collection-is-a-time-capsule-of-its-american-history").build()));
    calls.put("autoblog_search", () -> client.autoblogSearch(AutoblogSearchParams.builder().build()));
    calls.put("autodoc_product", () -> client.autodocProduct(AutodocProductParams.builder().query("https://www.auto-doc.fr/ridex/7999541").build()));
    calls.put("autodoc_product_related", () -> client.autodocProductRelated(AutodocProductRelatedParams.builder().query("https://www.auto-doc.fr/ridex/7999541").makerId(93).vehicleType("test").makerName("RENAULT").productId(7999541).build()));
    calls.put("autodoc_search", () -> client.autodocSearch(AutodocSearchParams.builder().query("https://www.auto-doc.fr/search?keyword=frein").build()));
    calls.put("autoeurope_result", () -> client.autoeuropeResult(AutoeuropeResultParams.builder().offerId("3CD30DE2D9BE4CE8FC28E20D2702FCC7").pickup("CDG").pickupDate("2026-11-06").dropoffDate("2026-11-09").build()));
    calls.put("autoeurope_search", () -> client.autoeuropeSearch(AutoeuropeSearchParams.builder().pickup("CDG").pickupDate("2026-11-06").dropoffDate("2026-11-09").build()));
    calls.put("autoscout24_ad", () -> client.autoscout24Ad(Autoscout24AdParams.builder().query("https://www.autoscout24.fr/offres/porsche-macan-s-diesel-pano-1-hand-diesel-or-cat_ma57mo20311-547632b2-e4fc-47f3-8143-1a2d7b276366").build()));
    calls.put("autoscout24_search", () -> client.autoscout24Search(Autoscout24SearchParams.builder().query("https://www.autoscout24.fr/lst/volkswagen/golf?atype=C").build()));
    calls.put("autotrader_ad", () -> client.autotraderAd(AutotraderAdParams.builder().query("https://www.autotrader.co.uk/car-details/202606053030491").build()));
    calls.put("autotrader_search", () -> client.autotraderSearch(AutotraderSearchParams.builder().query("https://www.autotrader.co.uk/car-search?channel=cars&postcode=W1F%208EB&price_search_type=total&sort=relevance&page=1").build()));
    calls.put("bbc_article", () -> client.bbcArticle(BbcArticleParams.builder().query("https://www.bbc.com/news/articles/cmkgk17zkgqeo").build()));
    calls.put("bbc_search", () -> client.bbcSearch(BbcSearchParams.builder().build()));
    calls.put("bellingcat_article", () -> client.bellingcatArticle(BellingcatArticleParams.builder().query("https://www.bellingcat.com/news/2026/12/05/beyond-nitazenes-a-new-generation-of-deadly-synthetic-opioids-emerges/").build()));
    calls.put("bellingcat_search", () -> client.bellingcatSearch(BellingcatSearchParams.builder().build()));
    calls.put("benzinga_article", () -> client.benzingaArticle(BenzingaArticleParams.builder().query("https://www.benzinga.com").build()));
    calls.put("benzinga_search", () -> client.benzingaSearch(BenzingaSearchParams.builder().build()));
    calls.put("bestbuy_product", () -> client.bestbuyProduct(BestbuyProductParams.builder().query("https://www.bestbuy.com/product/gigabyte-aero-x16-copilot-pc-165hz-wqxga-rtx-5070-ryzen-ai-7-350-1tb-ssd-16gb-ddr5-windows-11-lunar-white/J3GWPQC2RQ").build()));
    calls.put("bestbuy_product_reviews", () -> client.bestbuyProductReviews(BestbuyProductReviewsParams.builder().query("test").build()));
    calls.put("bestbuy_search", () -> client.bestbuySearch(BestbuySearchParams.builder().query("machine").build()));
    calls.put("betalist_search", () -> client.betalistSearch(BetalistSearchParams.builder().query("ai").build()));
    calls.put("betalist_startup", () -> client.betalistStartup(BetalistStartupParams.builder().query("batchdata").build()));
    calls.put("bfmtv_article", () -> client.bfmtvArticle(BfmtvArticleParams.builder().query("https://www.bfmtv.com/economie/economie-social/david-lisnard-voudrait-il-privatiser-la-secu-il-faut-fouiller-dans-son-site-de-campagne-pour-decouvrir-ce-qu-il-veut-faire-s-inspirer-du-modele-neerlandais_AV-202612040106.html").build()));
    calls.put("bfmtv_search", () -> client.bfmtvSearch(BfmtvSearchParams.builder().build()));
    calls.put("bhphotovideo_product", () -> client.bhphotovideoProduct(BhphotovideoProductParams.builder().query("1948568-REG").build()));
    calls.put("bhphotovideo_search", () -> client.bhphotovideoSearch(BhphotovideoSearchParams.builder().query("sandisk extreme pro").build()));
    calls.put("bigmat_product", () -> client.bigmatProduct(BigmatProductParams.builder().query("test").build()));
    calls.put("bigmat_search", () -> client.bigmatSearch(BigmatSearchParams.builder().query("ciment").build()));
    calls.put("bild_article", () -> client.bildArticle(BildArticleParams.builder().query("https://www.bild.de/ratgeber/gesundheit/kinder/bild-kindergesundheitsgipfel-83891608.bild.html").build()));
    calls.put("bild_search", () -> client.bildSearch(BildSearchParams.builder().build()));
    calls.put("billboard_article", () -> client.billboardArticle(BillboardArticleParams.builder().query("https://www.billboard.com/music/chart-beat/grand-theft-auto-iv-album-second-week-atop-billboard-200-1236396437/").build()));
    calls.put("billboard_search", () -> client.billboardSearch(BillboardSearchParams.builder().build()));
    calls.put("bing_search", () -> client.bingSearch(BingSearchParams.builder().query("artificial intelligence news 2024").build()));
    calls.put("biopharmadive_article", () -> client.biopharmadiveArticle(BiopharmadiveArticleParams.builder().query("https://www.biopharmadive.com/news/biotech-charts-fda-leadership-changes-pd1-vegf-stocks/876410/").build()));
    calls.put("biopharmadive_search", () -> client.biopharmadiveSearch(BiopharmadiveSearchParams.builder().build()));
    calls.put("bitiba_product", () -> client.bitibaProduct(BitibaProductParams.builder().query("75036. A search link returns 400.").build()));
    calls.put("bitiba_search", () -> client.bitibaSearch(BitibaSearchParams.builder().query("test").build()));
    calls.put("bland_ad", () -> client.blandAd(BlandAdParams.builder().query("https://www.bland.is/til-solu/raftaeki/simar-og-fylgihlutir/iphone-17/5307471/").build()));
    calls.put("bland_search", () -> client.blandSearch(BlandSearchParams.builder().query("iphone").build()));
    calls.put("bleacherreport_article", () -> client.bleacherreportArticle(BleacherreportArticleParams.builder().query("https://bleacherreport.com/articles/25541172-2026-nfl-week-13-biggest-takeaways-every-team").build()));
    calls.put("bleacherreport_search", () -> client.bleacherreportSearch(BleacherreportSearchParams.builder().build()));
    calls.put("bleepingcomputer_article", () -> client.bleepingcomputerArticle(BleepingcomputerArticleParams.builder().query("https://www.bleepingcomputer.com/news/security/fbi-urges-automated-defenses-against-ai-powered-cyberattacks/").build()));
    calls.put("bleepingcomputer_search", () -> client.bleepingcomputerSearch(BleepingcomputerSearchParams.builder().build()));
    calls.put("blocket_ad", () -> client.blocketAd(BlocketAdParams.builder().query("https://www.blocket.se/recommerce/forsale/item/28139555").build()));
    calls.put("blocket_search", () -> client.blocketSearch(BlocketSearchParams.builder().query("cykel").build()));
    calls.put("bol_product", () -> client.bolProduct(BolProductParams.builder().query("9300000240171676").build()));
    calls.put("bol_search", () -> client.bolSearch(BolSearchParams.builder().query("lego").build()));
    calls.put("booking_attraction_info", () -> client.bookingAttractionInfo(BookingAttractionInfoParams.builder().query("https://www.booking.com/attractions/fr/pre4ksvwxdrd-seine-river-sightseeing-cruise.fr.html").build()));
    calls.put("booking_attraction_search", () -> client.bookingAttractionSearch(BookingAttractionSearchParams.builder().query("https://www.booking.com/attractions/searchresults/fr/paris.fr.html").build()));
    calls.put("booking_car_search", () -> client.bookingCarSearch(BookingCarSearchParams.builder().query("Paris").build()));
    calls.put("booking_destination_countries", () -> client.bookingDestinationCountries(BookingDestinationCountriesParams.builder().build()));
    calls.put("booking_destination_info", () -> client.bookingDestinationInfo(BookingDestinationInfoParams.builder().query("https://www.booking.com/city/fr/paris.fr.html").build()));
    calls.put("booking_flight_search", () -> client.bookingFlightSearch(BookingFlightSearchParams.builder().query("PAR-LON").build()));
    calls.put("booking_hotel_info", () -> client.bookingHotelInfo(BookingHotelInfoParams.builder().query("https://www.booking.com/hotel/fr/elysee-montmartre.fr.html").build()));
    calls.put("booking_hotel_reviews", () -> client.bookingHotelReviews(BookingHotelReviewsParams.builder().query("https://www.booking.com/hotel/fr/elysee-montmartre.fr.html").build()));
    calls.put("booking_hotel_search", () -> client.bookingHotelSearch(BookingHotelSearchParams.builder().query("Paris").build()));
    calls.put("booking_location_search", () -> client.bookingLocationSearch(BookingLocationSearchParams.builder().query("Paris").build()));
    calls.put("boulanger_product", () -> client.boulangerProduct(BoulangerProductParams.builder().query("https://www.boulanger.com/ref/1193303").build()));
    calls.put("boulanger_search", () -> client.boulangerSearch(BoulangerSearchParams.builder().query("aspirateur").build()));
    calls.put("boursier_article", () -> client.boursierArticle(BoursierArticleParams.builder().query("https://www.boursier.com/actions/actualites/news/nvidia-reporte-son-depot-10-q-des-comptes-trimestriels-est-ce-gravissime-999673.html").build()));
    calls.put("boursier_search", () -> client.boursierSearch(BoursierSearchParams.builder().build()));
    calls.put("boursorama_article", () -> client.boursoramaArticle(BoursoramaArticleParams.builder().query("https://www.boursorama.com/actualite-economique/actualites/budget-le-senat-s-oppose-frontalement-au-gouvernement-sur-le-photovoltaique-84751d19109d7aec7830ef34820cff8f").build()));
    calls.put("boursorama_search", () -> client.boursoramaSearch(BoursoramaSearchParams.builder().build()));
    calls.put("brave_search", () -> client.braveSearch(BraveSearchParams.builder().query("best programming languages 2024").build()));
    calls.put("breakingdefense_article", () -> client.breakingdefenseArticle(BreakingdefenseArticleParams.builder().query("https://breakingdefense.com/2026/12/lockheed-eyes-european-partners-for-low-cost-ground-launched-jassm-cruise-missile-exec/").build()));
    calls.put("breakingdefense_search", () -> client.breakingdefenseSearch(BreakingdefenseSearchParams.builder().build()));
    calls.put("bricklink_product", () -> client.bricklinkProduct(BricklinkProductParams.builder().query("test").build()));
    calls.put("bricklink_search", () -> client.bricklinkSearch(BricklinkSearchParams.builder().query("test").build()));
    calls.put("brickwatch_search", () -> client.brickwatchSearch(BrickwatchSearchParams.builder().query("test").build()));
    calls.put("brickwatch_set", () -> client.brickwatchSet(BrickwatchSetParams.builder().query("test").build()));
    calls.put("bricodepot_product", () -> client.bricodepotProduct(BricodepotProductParams.builder().query("https://www.bricodepot.fr/p/3373270014082/compresseur-coaxial-50l-vertical-10-bars-accessoires-1").build()));
    calls.put("bricodepot_search", () -> client.bricodepotSearch(BricodepotSearchParams.builder().query("https://www.bricodepot.fr/produits/outillage/outillage-electroportatif-a-main-et-accessoire/perceuse-visseuse-et-outillage-de-percage/perceuse-visseuse-et-perceuse-a-percussion-sans-fil").build()));
    calls.put("bricorama_product", () -> client.bricoramaProduct(BricoramaProductParams.builder().query("https://www.bricorama.fr/p/perceuse-visseuse-sans-fil-18v/3999991691267").build()));
    calls.put("bricorama_search", () -> client.bricoramaSearch(BricoramaSearchParams.builder().query("perceuse").build()));
    calls.put("businessinsider_article", () -> client.businessinsiderArticle(BusinessinsiderArticleParams.builder().query("https://www.businessinsider.com/career-coaches-millennials-job-market-anxiety-quitting-2026-12").build()));
    calls.put("businessinsider_search", () -> client.businessinsiderSearch(BusinessinsiderSearchParams.builder().build()));
    calls.put("canarymedia_article", () -> client.canarymediaArticle(CanarymediaArticleParams.builder().query("https://www.canarymedia.com/articles/solar/2026-year-of-lost-solar-north-carolina").build()));
    calls.put("canarymedia_search", () -> client.canarymediaSearch(CanarymediaSearchParams.builder().build()));
    calls.put("capital_article", () -> client.capitalArticle(CapitalArticleParams.builder().query("https://www.capital.fr/votre-retraite/pension-revalorisee-en-2027-les-pensions-des-retraites-seront-indexees-assure-jean-philippe-tanguy-1532452").build()));
    calls.put("capital_search", () -> client.capitalSearch(CapitalSearchParams.builder().build()));
    calls.put("capterra_reviews", () -> client.capterraReviews(CapterraReviewsParams.builder().query("test").build()));
    calls.put("capterra_search", () -> client.capterraSearch(CapterraSearchParams.builder().query("project-management-software").build()));
    calls.put("carnival_search", () -> client.carnivalSearch(CarnivalSearchParams.builder().build()));
    calls.put("carrefour_product", () -> client.carrefourProduct(CarrefourProductParams.builder().query("https://www.carrefour.fr/p/oeufs-de-caille-le-gaulois-3266980075934").build()));
    calls.put("carrefour_search", () -> client.carrefourSearch(CarrefourSearchParams.builder().query("pomme").build()));
    calls.put("carrefour_suggest", () -> client.carrefourSuggest(CarrefourSuggestParams.builder().query("coca").build()));
    calls.put("castorama_product", () -> client.castoramaProduct(CastoramaProductParams.builder().query("https://www.castorama.fr/mastic-bain-et-cuisine-rubson-blanc-280ml/5410091628840_CAFR.prd").build()));
    calls.put("castorama_search", () -> client.castoramaSearch(CastoramaSearchParams.builder().query("joint-silicone").build()));
    calls.put("cbsnews_article", () -> client.cbsnewsArticle(CbsnewsArticleParams.builder().query("https://www.cbsnews.com/news/chuck-schumer-retiring-2028-senate-democrats/").build()));
    calls.put("cbsnews_search", () -> client.cbsnewsSearch(CbsnewsSearchParams.builder().build()));
    calls.put("cbssports_article", () -> client.cbssportsArticle(CbssportsArticleParams.builder().query("https://www.cbssports.com/betting/news/college-football/").build()));
    calls.put("cbssports_search", () -> client.cbssportsSearch(CbssportsSearchParams.builder().build()));
    calls.put("cdiscount_product", () -> client.cdiscountProduct(CdiscountProductParams.builder().query("https://www.cdiscount.com/dp.aspx?sku=geb3283981070560").build()));
    calls.put("cdiscount_product_offer", () -> client.cdiscountProductOffer(CdiscountProductOfferParams.builder().query("https://www.cdiscount.com/mp-352880-auc3283981039048.html").build()));
    calls.put("cdiscount_search", () -> client.cdiscountSearch(CdiscountSearchParams.builder().query("https://www.cdiscount.com/search/10/laptop.html").build()));
    calls.put("celebritycruises_search", () -> client.celebritycruisesSearch(CelebritycruisesSearchParams.builder().query("https://www.celebritycruises.com/cruises").build()));
    calls.put("centris_property", () -> client.centrisProperty(CentrisPropertyParams.builder().query("https://www.centris.ca/en/condos~for-sale~montreal-le-sud-ouest/17796540").build()));
    calls.put("centris_search", () -> client.centrisSearch(CentrisSearchParams.builder().query("montreal").build()));
    calls.put("cfnewsimmo_article", () -> client.cfnewsimmoArticle(CfnewsimmoArticleParams.builder().query("https://www.cfnewsimmo.net/L-actualite/Transactions/Panattoni-deploie-ses-capitaux-en-Alsace-509791").build()));
    calls.put("cfnewsimmo_search", () -> client.cfnewsimmoSearch(CfnewsimmoSearchParams.builder().build()));
    calls.put("cfodive_article", () -> client.cfodiveArticle(CfodiveArticleParams.builder().query("https://www.cfodive.com/news/us-employers-unexpectedly-shed-6000-jobs-last-month-hiring-slowed/876496/").build()));
    calls.put("cfodive_search", () -> client.cfodiveSearch(CfodiveSearchParams.builder().build()));
    calls.put("challenges_article", () -> client.challengesArticle(ChallengesArticleParams.builder().query("https://www.challenges.fr/economie/exclusif-les-grands-patrons-parlent-moins-mais-on-parle-toujours-deux-decouvrez-le-classement-challenges-des-patrons-les-plus-influents-de-france_647160").build()));
    calls.put("challenges_search", () -> client.challengesSearch(ChallengesSearchParams.builder().build()));
    calls.put("chewy_product", () -> client.chewyProduct(ChewyProductParams.builder().query("test").build()));
    calls.put("chewy_search", () -> client.chewySearch(ChewySearchParams.builder().query("test").build()));
    calls.put("chrono24_product", () -> client.chrono24Product(Chrono24ProductParams.builder().query("test").build()));
    calls.put("chrono24_search", () -> client.chrono24Search(Chrono24SearchParams.builder().build()));
    calls.put("clarin_article", () -> client.clarinArticle(ClarinArticleParams.builder().query("https://www.clarin.com/deportes/f1-gp-abu-dhabi-colapinto-vivo-hora-carrera-grilla-largada-ver-formula-1_0_If5ryCEiN4.html").build()));
    calls.put("clarin_search", () -> client.clarinSearch(ClarinSearchParams.builder().build()));
    calls.put("clearedjobs_job", () -> client.clearedjobsJob(ClearedjobsJobParams.builder().query("analyst-washington-district-of-columbia-1902823.").build()));
    calls.put("clearedjobs_search", () -> client.clearedjobsSearch(ClearedjobsSearchParams.builder().query("analyst. A job URL returns 400.").build()));
    calls.put("climatehome_article", () -> client.climatehomeArticle(ClimatehomeArticleParams.builder().query("https://www.climatechangenews.com/2026/12/04/ipcc-agrees-2027-budget-but-leaves-key-meetings-hostage-to-report-timeline-row/").build()));
    calls.put("climatehome_search", () -> client.climatehomeSearch(ClimatehomeSearchParams.builder().build()));
    calls.put("cna_article", () -> client.cnaArticle(CnaArticleParams.builder().query("https://www.channelnewsasia.com/singapore/jetstar-airways-budget-airlines-singapore-travellers-6607741").build()));
    calls.put("cna_search", () -> client.cnaSearch(CnaSearchParams.builder().build()));
    calls.put("cnbc_article", () -> client.cnbcArticle(CnbcArticleParams.builder().query("https://www.cnbc.com/2026/12/03/stock-market-today-live-updates.html").build()));
    calls.put("cnbc_search", () -> client.cnbcSearch(CnbcSearchParams.builder().build()));
    calls.put("cnn_article", () -> client.cnnArticle(CnnArticleParams.builder().query("https://www.cnn.com/2026/12/06/politics/live-news/chuck-schumer-senate-democrats").build()));
    calls.put("cnn_search", () -> client.cnnSearch(CnnSearchParams.builder().build()));
    calls.put("cointelegraph_article", () -> client.cointelegraphArticle(CointelegraphArticleParams.builder().query("https://cointelegraph.com/news/nsa-mulls-restrictions-on-ai-powered-cryptography-research-reuters").build()));
    calls.put("cointelegraph_search", () -> client.cointelegraphSearch(CointelegraphSearchParams.builder().build()));
    calls.put("company", () -> client.company(CompanyParams.builder().query("gucci.com").build()));
    calls.put("coolblue_product", () -> client.coolblueProduct(CoolblueProductParams.builder().query("https://www.coolblue.be/nl/product/905648/sony-wh-1000xm5-zwart.html").build()));
    calls.put("coolblue_search", () -> client.coolblueSearch(CoolblueSearchParams.builder().query("sony wh-1000xm5").build()));
    calls.put("coolshop_product", () -> client.coolshopProduct(CoolshopProductParams.builder().query("https://www.coolshop.is/vara/lego-lego-iconic-festive-gingerbread-house-40809/23T87K/").build()));
    calls.put("coolshop_search", () -> client.coolshopSearch(CoolshopSearchParams.builder().query("lego").build()));
    calls.put("copart_lot", () -> client.copartLot(CopartLotParams.builder().query("55295666").build()));
    calls.put("copart_search", () -> client.copartSearch(CopartSearchParams.builder().query("chevrolet").build()));
    calls.put("corriere_article", () -> client.corriereArticle(CorriereArticleParams.builder().query("https://www.corriere.it/elezioni/2027/politiche/sondaggi/26_novembre_28/sondaggio-pagnoncelli-fdi-scende-eb69044b-e303-4b71-a414-05cd0f36exlk.shtml").build()));
    calls.put("corriere_search", () -> client.corriereSearch(CorriereSearchParams.builder().build()));
    calls.put("costacrociere_search", () -> client.costacrociereSearch(CostacrociereSearchParams.builder().build()));
    calls.put("costco_product", () -> client.costcoProduct(CostcoProductParams.builder().query("4000266385").build()));
    calls.put("costco_search", () -> client.costcoSearch(CostcoSearchParams.builder().query("home").build()));
    calls.put("courthousenews_article", () -> client.courthousenewsArticle(CourthousenewsArticleParams.builder().query("https://www.courthousenews.com/supreme-court-wont-block-firing-squad-execution-of-fort-hood-shooter/").build()));
    calls.put("courthousenews_search", () -> client.courthousenewsSearch(CourthousenewsSearchParams.builder().build()));
    calls.put("craigslist_ad", () -> client.craigslistAd(CraigslistAdParams.builder().query("https://www.craigslist.org/view/d/brooklyn-columbia-mens-rapid-rivers/4PqnjGuq6faA85haaiLjDt").build()));
    calls.put("craigslist_search", () -> client.craigslistSearch(CraigslistSearchParams.builder().query("bicycle").build()));
    calls.put("crunchbase_company_info", () -> client.crunchbaseCompanyInfo(CrunchbaseCompanyInfoParams.builder().build()));
    calls.put("crunchbase_event", () -> client.crunchbaseEvent(CrunchbaseEventParams.builder().query("london-tech-week-2025").build()));
    calls.put("crunchbase_funding_round", () -> client.crunchbaseFundingRound(CrunchbaseFundingRoundParams.builder().query("openai-secondary-market--3bab6e98").build()));
    calls.put("crunchbase_funding_rounds", () -> client.crunchbaseFundingRounds(CrunchbaseFundingRoundsParams.builder().build()));
    calls.put("crunchbase_people_info", () -> client.crunchbasePeopleInfo(CrunchbasePeopleInfoParams.builder().query("alex-martin").build()));
    calls.put("crunchbase_search", () -> client.crunchbaseSearch(CrunchbaseSearchParams.builder().query("openai").build()));
    calls.put("cultura_product", () -> client.culturaProduct(CulturaProductParams.builder().query("https://www.cultura.com/p-harry-potter-et-le-prisonnier-d-azkaban-illustre-par-minalima-9782075193993.html").build()));
    calls.put("cultura_search", () -> client.culturaSearch(CulturaSearchParams.builder().query("harry potter").build()));
    calls.put("cyberscoop_article", () -> client.cyberscoopArticle(CyberscoopArticleParams.builder().query("https://cyberscoop.com/anthropic-openai-cryptography-weaknesses-post-quantum-migration/").build()));
    calls.put("cyberscoop_search", () -> client.cyberscoopSearch(CyberscoopSearchParams.builder().build()));
    calls.put("cybersecuritydive_article", () -> client.cybersecuritydiveArticle(CybersecuritydiveArticleParams.builder().query("https://www.cybersecuritydive.com/news/doordash-november-cyberattack-automated-ai-tools/876429/").build()));
    calls.put("cybersecuritydive_search", () -> client.cybersecuritydiveSearch(CybersecuritydiveSearchParams.builder().build()));
    calls.put("daft_property", () -> client.daftProperty(DaftPropertyParams.builder().query("test").build()));
    calls.put("daft_search", () -> client.daftSearch(DaftSearchParams.builder().query("dublin").build()));
    calls.put("dailydev_post", () -> client.dailydevPost(DailydevPostParams.builder().query("https://daily.dev/posts/it-s-not-just-you-next-js-is-getting-harder-to-use-g9eaukjmn").build()));
    calls.put("dailydev_search", () -> client.dailydevSearch(DailydevSearchParams.builder().query("react").build()));
    calls.put("dailymaverick_article", () -> client.dailymaverickArticle(DailymaverickArticleParams.builder().query("https://www.dailymaverick.co.za/article/2026-12-05-geordin-hill-lewis-holds-the-key-to-south-africas-data-centre-future/").build()));
    calls.put("dailymaverick_search", () -> client.dailymaverickSearch(DailymaverickSearchParams.builder().build()));
    calls.put("darkreading_article", () -> client.darkreadingArticle(DarkreadingArticleParams.builder().query("https://www.darkreading.com/cyber-risk/security-skeptic-guide-frontier-model-speculation").build()));
    calls.put("darkreading_search", () -> client.darkreadingSearch(DarkreadingSearchParams.builder().build()));
    calls.put("darty_product", () -> client.dartyProduct(DartyProductParams.builder().query("https://www.darty.com/nav/achat/petit_electromenager/aspirateur-balai_main/aspirateur_balai/dyson_piston_animal.html").build()));
    calls.put("darty_search", () -> client.dartySearch(DartySearchParams.builder().query("aspirateur").build()));
    calls.put("datasets_linkedin_company", () -> client.datasetsLinkedinCompany(DatasetsLinkedinCompanyParams.builder().build()));
    calls.put("dba_ad", () -> client.dbaAd(DbaAdParams.builder().query("https://www.dba.dk/recommerce/forsale/item/26892479").build()));
    calls.put("dba_search", () -> client.dbaSearch(DbaSearchParams.builder().query("cykel").build()));
    calls.put("deadline_article", () -> client.deadlineArticle(DeadlineArticleParams.builder().query("https://deadline.com/2026/12/box-office-violent-night-2-hunger-games-1237240635/").build()));
    calls.put("deadline_search", () -> client.deadlineSearch(DeadlineSearchParams.builder().build()));
    calls.put("dealseek_deal", () -> client.dealseekDeal(DealseekDealParams.builder().query("https://dealseek.com/dp/B0GWFGPMQ4").build()));
    calls.put("dealseek_search", () -> client.dealseekSearch(DealseekSearchParams.builder().query("laptop").build()));
    calls.put("decathlon_product", () -> client.decathlonProduct(DecathlonProductParams.builder().query("https://www.decathlon.fr/p/gourde-alu-1l-avec-bouchon-instantane-composee-a-100percent-dalu-recycle-bleu/330041/c98m8612536").build()));
    calls.put("decathlon_search", () -> client.decathlonSearch(DecathlonSearchParams.builder().query("gourde").build()));
    calls.put("decrypt_article", () -> client.decryptArticle(DecryptArticleParams.builder().query("https://decrypt.co/news/artificial-intelligence").build()));
    calls.put("decrypt_search", () -> client.decryptSearch(DecryptSearchParams.builder().build()));
    calls.put("defensenews_article", () -> client.defensenewsArticle(DefensenewsArticleParams.builder().query("https://www.defensenews.com/news/pentagon-congress/2026/11/30/majority-of-listings-in-tricare-provider-directories-are-inaccurate-watchdog-finds/").build()));
    calls.put("defensenews_search", () -> client.defensenewsSearch(DefensenewsSearchParams.builder().build()));
    calls.put("democracynow_article", () -> client.democracynowArticle(DemocracynowArticleParams.builder().query("https://www.democracynow.org/2026/12/4/nvidia_huang").build()));
    calls.put("democracynow_search", () -> client.democracynowSearch(DemocracynowSearchParams.builder().build()));
    calls.put("depop_product", () -> client.depopProduct(DepopProductParams.builder().query("test").build()));
    calls.put("depop_search", () -> client.depopSearch(DepopSearchParams.builder().query("test").build()));
    calls.put("despegar_ad", () -> client.despegarAd(DespegarAdParams.builder().query("test").build()));
    calls.put("despegar_flight_search", () -> client.despegarFlightSearch(DespegarFlightSearchParams.builder().query("BUE-MAD").build()));
    calls.put("despegar_hotel_rooms", () -> client.despegarHotelRooms(DespegarHotelRoomsParams.builder().query("https://www.despegar.com.ar/accommodations/detail/1612020/2026-12-15/2026-12-16/2").build()));
    calls.put("despegar_location_search", () -> client.despegarLocationSearch(DespegarLocationSearchParams.builder().query("Buenos Aires").build()));
    calls.put("despegar_search", () -> client.despegarSearch(DespegarSearchParams.builder().query("Buenos Aires").build()));
    calls.put("devhunt_product", () -> client.devhuntProduct(DevhuntProductParams.builder().query("spring-prompt").build()));
    calls.put("devhunt_search", () -> client.devhuntSearch(DevhuntSearchParams.builder().query("https://devhunt.org/tools/ai").build()));
    calls.put("digikey_product", () -> client.digikeyProduct(DigikeyProductParams.builder().query("https://www.digikey.fr/fr/products/detail/phoenix-contact/2981965/3604293").build()));
    calls.put("digikey_search", () -> client.digikeySearch(DigikeySearchParams.builder().query("phoenix contact").build()));
    calls.put("dior_product", () -> client.diorProduct(DiorProductParams.builder().query("test").build()));
    calls.put("doaj_article", () -> client.doajArticle(DoajArticleParams.builder().query("000004687a3a411cb466625281f2ceb0.").build()));
    calls.put("doaj_journal", () -> client.doajJournal(DoajJournalParams.builder().query("2747-173X.").build()));
    calls.put("doaj_search", () -> client.doajSearch(DoajSearchParams.builder().query("climate. An article or journal URL returns 400.").build()));
    calls.put("domain_dnsbl", () -> client.domainDnsbl(DomainDnsblParams.builder().query("185.122.10.10").build()));
    calls.put("domain_malicious", () -> client.domainMalicious(DomainMaliciousParams.builder().query("197.33.189.70").build()));
    calls.put("domain_whois", () -> client.domainWhois(DomainWhoisParams.builder().query("piloterr.com").build()));
    calls.put("domaincomau_property", () -> client.domaincomauProperty(DomaincomauPropertyParams.builder().query("https://www.domain.com.au/7d-27-31-ocean-street-n-bondi-nsw-2026-2021178032").build()));
    calls.put("domaincomau_search", () -> client.domaincomauSearch(DomaincomauSearchParams.builder().query("Bondi NSW 2026").build()));
    calls.put("donedeal_ad", () -> client.donedealAd(DonedealAdParams.builder().query("https://www.donedeal.ie/phones-for-sale/iphone-15-pink/43495555").build()));
    calls.put("donedeal_search", () -> client.donedealSearch(DonedealSearchParams.builder().query("iphone").build()));
    calls.put("duckduckgo_search", () -> client.duckduckgoSearch(DuckduckgoSearchParams.builder().query("test").build()));
    calls.put("e360_article", () -> client.e360Article(E360ArticleParams.builder().query("https://e360.yale.edu/features/2026-midterm-elections-states-environment").build()));
    calls.put("e360_search", () -> client.e360Search(E360SearchParams.builder().build()));
    calls.put("ebay_product", () -> client.ebayProduct(EbayProductParams.builder().query("257758922911").build()));
    calls.put("ebay_search", () -> client.ebaySearch(EbaySearchParams.builder().query("laptop").build()));
    calls.put("elcorteingles_product", () -> client.elcorteinglesProduct(ElcorteinglesProductParams.builder().query("A200910175").build()));
    calls.put("elcorteingles_search", () -> client.elcorteinglesSearch(ElcorteinglesSearchParams.builder().query("marino").build()));
    calls.put("eleclerc_product", () -> client.eleclercProduct(EleclercProductParams.builder().query("3564700201442").build()));
    calls.put("eleclerc_search", () -> client.eleclercSearch(EleclercSearchParams.builder().query("pomme").build()));
    calls.put("eleclerc_suggest", () -> client.eleclercSuggest(EleclercSuggestParams.builder().query("pomme").build()));
    calls.put("electrek_article", () -> client.electrekArticle(ElectrekArticleParams.builder().query("https://electrek.co/2026/12/04/tesla-china-partial-approval-assisted-driving-vs-fsd/").build()));
    calls.put("electrek_search", () -> client.electrekSearch(ElectrekSearchParams.builder().build()));
    calls.put("elkjop_product", () -> client.elkjopProduct(ElkjopProductParams.builder().query("https://www.elgiganten.dk/product/mobil-tablet-smartwatch/mobiltelefon/samsung-galaxy-a57-5g-smartphone-8128gb-marinebla/1059805").build()));
    calls.put("elkjop_search", () -> client.elkjopSearch(ElkjopSearchParams.builder().query("hovedtelefoner").build()));
    calls.put("elko_product", () -> client.elkoProduct(ElkoProductParams.builder().query("https://elko.is/vorur/apple-airpods-pro-3-406385/MFHP4ZMA").build()));
    calls.put("elko_search", () -> client.elkoSearch(ElkoSearchParams.builder().query("iphone").build()));
    calls.put("elmundo_article", () -> client.elmundoArticle(ElmundoArticleParams.builder().query("https://www.elmundo.es/espana/2026/12/06/6b1562b5fc6c8323778b4577.html").build()));
    calls.put("elmundo_search", () -> client.elmundoSearch(ElmundoSearchParams.builder().build()));
    calls.put("elpais_article", () -> client.elpaisArticle(ElpaisArticleParams.builder().query("https://elpais.com/espana/2026-12-06/feijoo-una-coalicion-bien-acordada-da-estabilidad-a-la-nacion.html").build()));
    calls.put("elpais_search", () -> client.elpaisSearch(ElpaisSearchParams.builder().build()));
    calls.put("email_analyzes", () -> client.emailAnalyzes(EmailAnalyzesParams.builder().query("airbus.com").build()));
    calls.put("email_finder", () -> client.emailFinder(EmailFinderParams.builder().query("Jane Doe").build()));
    calls.put("email_verify", () -> client.emailVerify(EmailVerifyParams.builder().query("jane.doe@example.com").build()));
    calls.put("endclothing_product", () -> client.endclothingProduct(EndclothingProductParams.builder().query("test").build()));
    calls.put("endclothing_search", () -> client.endclothingSearch(EndclothingSearchParams.builder().query("test").build()));
    calls.put("endpoints_article", () -> client.endpointsArticle(EndpointsArticleParams.builder().query("https://endpoints.news/topic-hub/ai-drug-discovery-news-analysis-and-interviews/").build()));
    calls.put("endpoints_search", () -> client.endpointsSearch(EndpointsSearchParams.builder().build()));
    calls.put("epicgames_product", () -> client.epicgamesProduct(EpicgamesProductParams.builder().query("test").build()));
    calls.put("epicgames_search", () -> client.epicgamesSearch(EpicgamesSearchParams.builder().query("test").build()));
    calls.put("etsy_listing", () -> client.etsyListing(EtsyListingParams.builder().query("https://www.etsy.com/listing/4325622429/handmade-ceramic-mug-natural-white").build()));
    calls.put("etsy_search", () -> client.etsySearch(EtsySearchParams.builder().query("ceramic mug").build()));
    calls.put("eurogamer_article", () -> client.eurogamerArticle(EurogamerArticleParams.builder().query("https://www.eurogamer.net/upcoming-video-games-2026-releases").build()));
    calls.put("eurogamer_search", () -> client.eurogamerSearch(EurogamerSearchParams.builder().build()));
    calls.put("euronews_article", () -> client.euronewsArticle(EuronewsArticleParams.builder().query("https://www.euronews.com/2026/12/06/poland-intercepts-russian-il-20-reconnaissance-plane-over-baltic-sea").build()));
    calls.put("euronews_search", () -> client.euronewsSearch(EuronewsSearchParams.builder().build()));
    calls.put("europages_company", () -> client.europagesCompany(EuropagesCompanyParams.builder().query("https://www.europages.fr/fr/company/synyco-sas-22106635").build()));
    calls.put("europages_search", () -> client.europagesSearch(EuropagesSearchParams.builder().query("emballage").build()));
    calls.put("eventbrite_event", () -> client.eventbriteEvent(EventbriteEventParams.builder().query("2002625586037").build()));
    calls.put("eventbrite_search", () -> client.eventbriteSearch(EventbriteSearchParams.builder().build()));
    calls.put("expedia_ad", () -> client.expediaAd(ExpediaAdParams.builder().query("https://www.expedia.com/New-York-Hotels-Hilton-New-York-Fashion-District.h3117215.Hotel-Information").build()));
    calls.put("expedia_flight", () -> client.expediaFlight(ExpediaFlightParams.builder().query("JFK-LAX").build()));
    calls.put("expedia_search", () -> client.expediaSearch(ExpediaSearchParams.builder().query("https://euro.expedia.net/Hotel-Search?currency=EUR&siteid=4400&destination=Toulouse").build()));
    calls.put("fashionphile_product", () -> client.fashionphileProduct(FashionphileProductParams.builder().query("celine-supple-shiny-lambskin-little-new-luggage-black-1978804").build()));
    calls.put("fashionphile_search", () -> client.fashionphileSearch(FashionphileSearchParams.builder().query("celine").build()));
    calls.put("fastcompany_article", () -> client.fastcompanyArticle(FastcompanyArticleParams.builder().query("https://www.fastcompany.com").build()));
    calls.put("fastcompany_search", () -> client.fastcompanySearch(FastcompanySearchParams.builder().build()));
    calls.put("faz_article", () -> client.fazArticle(FazArticleParams.builder().query("https://www.faz.net/aktuell/wirtschaft/mehr-wirtschaft/merz-klingbeil-und-die-reform-jetzt-kommt-die-rente-mit-70-accg-201735130.html").build()));
    calls.put("faz_search", () -> client.fazSearch(FazSearchParams.builder().build()));
    calls.put("fazier_product", () -> client.fazierProduct(FazierProductParams.builder().query("spumio-clean").build()));
    calls.put("fazier_search", () -> client.fazierSearch(FazierSearchParams.builder().query("daily").build()));
    calls.put("feedback", () -> client.feedback(FeedbackParams.builder().message("test").build()));
    calls.put("fiercepharma_article", () -> client.fiercepharmaArticle(FiercepharmaArticleParams.builder().query("https://www.fiercepharma.com").build()));
    calls.put("fiercepharma_search", () -> client.fiercepharmaSearch(FiercepharmaSearchParams.builder().build()));
    calls.put("finder_chewy_products", () -> client.finderChewyProducts(FinderChewyProductsParams.builder().build()));
    calls.put("finder_eleclerc_stores", () -> client.finderEleclercStores(FinderEleclercStoresParams.builder().query("paris").build()));
    calls.put("finder_google_countries", () -> client.finderGoogleCountries(FinderGoogleCountriesParams.builder().query("fr").build()));
    calls.put("finder_google_languages", () -> client.finderGoogleLanguages(FinderGoogleLanguagesParams.builder().query("french").build()));
    calls.put("finder_google_locations", () -> client.finderGoogleLocations(FinderGoogleLocationsParams.builder().query("Paris").build()));
    calls.put("finder_leroymerlin_products", () -> client.finderLeroymerlinProducts(FinderLeroymerlinProductsParams.builder().build()));
    calls.put("finder_leroymerlin_stores", () -> client.finderLeroymerlinStores(FinderLeroymerlinStoresParams.builder().query("balma").build()));
    calls.put("finder_linkedin_industries", () -> client.finderLinkedinIndustries(FinderLinkedinIndustriesParams.builder().query("software development").build()));
    calls.put("finder_mrbricolage_stores", () -> client.finderMrbricolageStores(FinderMrbricolageStoresParams.builder().query("matignon").build()));
    calls.put("finn_ad", () -> client.finnAd(FinnAdParams.builder().query("https://www.finn.no/recommerce/forsale/item/417198901").build()));
    calls.put("finn_search", () -> client.finnSearch(FinnSearchParams.builder().query("sykkel").build()));
    calls.put("fiverr_profile_info", () -> client.fiverrProfileInfo(FiverrProfileInfoParams.builder().query("https://www.fiverr.com/username").build()));
    calls.put("fiverr_search", () -> client.fiverrSearch(FiverrSearchParams.builder().query("https://www.fiverr.com/search/gigs?query=website+development").build()));
    calls.put("flipkart_product", () -> client.flipkartProduct(FlipkartProductParams.builder().query("https://www.flipkart.com/apple-iphone-15-black-128-gb/p/itm6ac6485515ae4").build()));
    calls.put("flipkart_search", () -> client.flipkartSearch(FlipkartSearchParams.builder().query("laptop").build()));
    calls.put("fnac_product", () -> client.fnacProduct(FnacProductParams.builder().query("23428278").build()));
    calls.put("fnac_search", () -> client.fnacSearch(FnacSearchParams.builder().query("iphone").build()));
    calls.put("folha_article", () -> client.folhaArticle(FolhaArticleParams.builder().query("https://www1.folha.uol.com.br/blogs/o-mundo-e-uma-bola/2026/12/gremio-e-mirassol-manipulam-resultado-e-ficara-por-isso-mesmo.shtml").build()));
    calls.put("folha_search", () -> client.folhaSearch(FolhaSearchParams.builder().build()));
    calls.put("forbes_article", () -> client.forbesArticle(ForbesArticleParams.builder().query("https://www.forbes.com").build()));
    calls.put("forbes_search", () -> client.forbesSearch(ForbesSearchParams.builder().build()));
    calls.put("foreignpolicy_article", () -> client.foreignpolicyArticle(ForeignpolicyArticleParams.builder().query("https://foreignpolicy.com/2026/11/30/spain-election-right-wing-vox-abascal-feijoo/").build()));
    calls.put("foreignpolicy_search", () -> client.foreignpolicySearch(ForeignpolicySearchParams.builder().build()));
    calls.put("forever21_product", () -> client.forever21Product(Forever21ProductParams.builder().query("test").build()));
    calls.put("fortune_article", () -> client.fortuneArticle(FortuneArticleParams.builder().query("https://fortune.com/2026/12/06/stock-market-today-23-5-trading-nvidia-jensen-huang-intelligence-hearing-fed-rate-hike-fomc-meeting/").build()));
    calls.put("fortune_search", () -> client.fortuneSearch(FortuneSearchParams.builder().build()));
    calls.put("fotocasa_ad", () -> client.fotocasaAd(FotocasaAdParams.builder().query("https://www.fotocasa.es/es/comprar/vivienda/madrid-capital/aire-acondicionado-calefaccion-terraza-ascensor-amueblado/190589697/d").build()));
    calls.put("fotocasa_search", () -> client.fotocasaSearch(FotocasaSearchParams.builder().query("madrid").build()));
    calls.put("foxnews_article", () -> client.foxnewsArticle(FoxnewsArticleParams.builder().query("https://www.foxnews.com/us/survivors-witnesses-recount-nidal-hasans-firing-squad-execution-17-years-after-fort-hood-attack").build()));
    calls.put("foxnews_search", () -> client.foxnewsSearch(FoxnewsSearchParams.builder().build()));
    calls.put("france24_article", () -> client.france24Article(France24ArticleParams.builder().query("https://www.france24.com/en/live/20261206-middle-east-live-israel-says-it-killed-hamas-military-chief-in-gaza-strike").build()));
    calls.put("france24_search", () -> client.france24Search(France24SearchParams.builder().build()));
    calls.put("franceinfo_article", () -> client.franceinfoArticle(FranceinfoArticleParams.builder().query("https://www.franceinfo.fr/monde/iran/crise-dans-le-detroit-d-ormuz/").build()));
    calls.put("franceinfo_search", () -> client.franceinfoSearch(FranceinfoSearchParams.builder().build()));
    calls.put("franchisedirect_franchise", () -> client.franchisedirectFranchise(FranchisedirectFranchiseParams.builder().query("https://www.franchisedirect.com/coffee-franchises/coffeenow").build()));
    calls.put("franchisedirect_search", () -> client.franchisedirectSearch(FranchisedirectSearchParams.builder().query("coffee").build()));
    calls.put("freightwaves_article", () -> client.freightwavesArticle(FreightwavesArticleParams.builder().query("https://www.freightwaves.com/news/borderlands-mexico-breaking-the-borders-digital-wall-could-transform-trucking-gateways").build()));
    calls.put("freightwaves_search", () -> client.freightwavesSearch(FreightwavesSearchParams.builder().build()));
    calls.put("fressnapf_product", () -> client.fressnapfProduct(FressnapfProductParams.builder().query("https://www.fressnapf.de/p/royal-canin-maxi-adult-15-kg-1003112004/").build()));
    calls.put("fressnapf_search", () -> client.fressnapfSearch(FressnapfSearchParams.builder().query("halsband").build()));
    calls.put("fromjapan_auction", () -> client.fromjapanAuction(FromjapanAuctionParams.builder().query("https://www.fromjapan.co.jp/japan/fr/auction/yahoo/input/x1255375564/").build()));
    calls.put("fromjapan_search", () -> client.fromjapanSearch(FromjapanSearchParams.builder().query("https://www.fromjapan.co.jp/japan/fr/item/search/dz/Al_11_Yh_RaRmMr_N_N_0A00ja0000_N/").build()));
    calls.put("funda_property", () -> client.fundaProperty(FundaPropertyParams.builder().query("https://www.funda.nl/detail/koop/amsterdam/appartement-hillegomstraat-57-1/44654106/").build()));
    calls.put("funda_search", () -> client.fundaSearch(FundaSearchParams.builder().query("amsterdam").build()));
    calls.put("g2_product_info", () -> client.g2ProductInfo(G2ProductInfoParams.builder().query("postman").build()));
    calls.put("gamekult_article", () -> client.gamekultArticle(GamekultArticleParams.builder().query("https://www.gamekult.com/jeux/the-legend-of-zelda-ocarina-of-time-3050889477.html").build()));
    calls.put("gamekult_search", () -> client.gamekultSearch(GamekultSearchParams.builder().build()));
    calls.put("github_user_info", () -> client.githubUserInfo(GithubUserInfoParams.builder().query("https://github.com/example-user").build()));
    calls.put("glassdoor_company_info", () -> client.glassdoorCompanyInfo(GlassdoorCompanyInfoParams.builder().query("1692882").build()));
    calls.put("glassdoor_company_search", () -> client.glassdoorCompanySearch(GlassdoorCompanySearchParams.builder().query("airbus").build()));
    calls.put("glassdoor_job_info", () -> client.glassdoorJobInfo(GlassdoorJobInfoParams.builder().query("1010283388161").build()));
    calls.put("glassdoor_job_search", () -> client.glassdoorJobSearch(GlassdoorJobSearchParams.builder().query("security").build()));
    calls.put("globeandmail_article", () -> client.globeandmailArticle(GlobeandmailArticleParams.builder().query("https://www.theglobeandmail.com/world/article-eight-killed-in-attack-on-canadian-operated-mining-project-in-pakistan/").build()));
    calls.put("globeandmail_search", () -> client.globeandmailSearch(GlobeandmailSearchParams.builder().build()));
    calls.put("globest_article", () -> client.globestArticle(GlobestArticleParams.builder().query("https://www.globest.com").build()));
    calls.put("globest_search", () -> client.globestSearch(GlobestSearchParams.builder().build()));
    calls.put("goat_prices", () -> client.goatPrices(GoatPricesParams.builder().query("test").build()));
    calls.put("goat_product", () -> client.goatProduct(GoatProductParams.builder().query("test").build()));
    calls.put("goat_search", () -> client.goatSearch(GoatSearchParams.builder().query("jordan").build()));
    calls.put("goat_trends", () -> client.goatTrends(GoatTrendsParams.builder().build()));
    calls.put("goodreads_book", () -> client.goodreadsBook(GoodreadsBookParams.builder().query("44767458").build()));
    calls.put("goodreads_search", () -> client.goodreadsSearch(GoodreadsSearchParams.builder().query("dune").build()));
    calls.put("google_images", () -> client.googleImages(GoogleImagesParams.builder().query("mountain landscape").build()));
    calls.put("google_jobs", () -> client.googleJobs(GoogleJobsParams.builder().query("software engineer").build()));
    calls.put("google_maps", () -> client.googleMaps(GoogleMapsParams.builder().query("coffee shop paris").build()));
    calls.put("google_news", () -> client.googleNews(GoogleNewsParams.builder().query("artificial intelligence news").build()));
    calls.put("google_search", () -> client.googleSearch(GoogleSearchParams.builder().query("best electric cars 2024").build()));
    calls.put("google_search_ai", () -> client.googleSearchAi(GoogleSearchAiParams.builder().query("what is mozilla firefox").build()));
    calls.put("google_search_autocomplete", () -> client.googleSearchAutocomplete(GoogleSearchAutocompleteParams.builder().query("coffee").build()));
    calls.put("google_shopping", () -> client.googleShopping(GoogleShoppingParams.builder().query("playstation 5").build()));
    calls.put("google_videos", () -> client.googleVideos(GoogleVideosParams.builder().query("paris travel guide").build()));
    calls.put("googleadstransparency_ad", () -> client.googleadstransparencyAd(GoogleadstransparencyAdParams.builder().query("https://adstransparency.google.com/advertiser/AR10904289436120383489/creative/CR10927354991047868417?region=FR").build()));
    calls.put("googleadstransparency_search", () -> client.googleadstransparencySearch(GoogleadstransparencySearchParams.builder().query("webapi.group").build()));
    calls.put("grainger_product", () -> client.graingerProduct(GraingerProductParams.builder().query("3FRU1").build()));
    calls.put("grainger_search", () -> client.graingerSearch(GraingerSearchParams.builder().query("carolina").build()));
    calls.put("greenhouse_job", () -> client.greenhouseJob(GreenhouseJobParams.builder().query("discord/8806482002 or https://job-boards.greenhouse.io/discord/jobs/8806482002.").build()));
    calls.put("greenhouse_search", () -> client.greenhouseSearch(GreenhouseSearchParams.builder().query("discord. A job URL returns 400.").build()));
    calls.put("grist_article", () -> client.gristArticle(GristArticleParams.builder().query("https://grist.org/culture/carspreading-suvs-fuel-economy-regulations/").build()));
    calls.put("grist_search", () -> client.gristSearch(GristSearchParams.builder().build()));
    calls.put("grocerydive_article", () -> client.grocerydiveArticle(GrocerydiveArticleParams.builder().query("https://www.grocerydive.com/news/the-friday-checkout-thanksgiving-foot-traffic-grocery-supermarkets/876347/").build()));
    calls.put("grocerydive_search", () -> client.grocerydiveSearch(GrocerydiveSearchParams.builder().build()));
    calls.put("gsaelibrary_contract", () -> client.gsaelibraryContract(GsaelibraryContractParams.builder().query("https://www.gsaelibrary.gsa.gov/ElibMain/contractorInfo.do?contractNumber=GS-07F-0239T&contractorName=US+RADAR+INC&executeQuery=YES").build()));
    calls.put("gsaelibrary_search", () -> client.gsaelibrarySearch(GsaelibrarySearchParams.builder().query("radar").build()));
    calls.put("guloggratis_ad", () -> client.guloggratisAd(GuloggratisAdParams.builder().query("https://www.guloggratis.dk/annonce/725ecc01-5d7b-4020-b9fb-c3c0de7126f7/dame-cykel").build()));
    calls.put("guloggratis_search", () -> client.guloggratisSearch(GuloggratisSearchParams.builder().query("cykel").build()));
    calls.put("gumtree_ad", () -> client.gumtreeAd(GumtreeAdParams.builder().query("https://www.gumtree.com/p/other-bikes/2025-giant-ar1-medium-gravel-bike/1805940481").build()));
    calls.put("gumtree_search", () -> client.gumtreeSearch(GumtreeSearchParams.builder().query("bicycle").build()));
    calls.put("haaretz_article", () -> client.haaretzArticle(HaaretzArticleParams.builder().query("https://www.haaretz.com/israel-news/israel-politics/2026-12-06/ty-article/.premium/eisenkot-set-to-announce-government-sunday-eyes-monday-swearing-in/000001a2-4a64-df29-afbb-7fed9a7d0000").build()));
    calls.put("haaretz_search", () -> client.haaretzSearch(HaaretzSearchParams.builder().build()));
    calls.put("hackernews_item", () -> client.hackernewsItem(HackernewsItemParams.builder().query("1").build()));
    calls.put("hackernews_search", () -> client.hackernewsSearch(HackernewsSearchParams.builder().query("python").build()));
    calls.put("hackernews_user", () -> client.hackernewsUser(HackernewsUserParams.builder().query("pg").build()));
    calls.put("healthcaredive_article", () -> client.healthcarediveArticle(HealthcarediveArticleParams.builder().query("https://www.healthcaredive.com/news/most-seniors-dont-know-about-medicares-glp-1-pilot/876469/").build()));
    calls.put("healthcaredive_search", () -> client.healthcarediveSearch(HealthcarediveSearchParams.builder().build()));
    calls.put("hermes_product", () -> client.hermesProduct(HermesProductParams.builder().query("test").build()));
    calls.put("hindustantimes_article", () -> client.hindustantimesArticle(HindustantimesArticleParams.builder().query("https://tech.hindustantimes.com/ht-verified/home-appliances/xiaomi-mijia-smart-air-purifier-6-review-i-tested-its-performance-during-peak-pollution-days-ht-verified-71796034518886.html").build()));
    calls.put("hindustantimes_search", () -> client.hindustantimesSearch(HindustantimesSearchParams.builder().build()));
    calls.put("hm_product", () -> client.hmProduct(HmProductParams.builder().query("test").build()));
    calls.put("hm_search", () -> client.hmSearch(HmSearchParams.builder().query("test").build()));
    calls.put("hollywoodreporter_article", () -> client.hollywoodreporterArticle(HollywoodreporterArticleParams.builder().query("https://www.hollywoodreporter.com/movies/movie-news/2026-la-film-critics-association-awards-winners-1236769190/").build()));
    calls.put("hollywoodreporter_search", () -> client.hollywoodreporterSearch(HollywoodreporterSearchParams.builder().build()));
    calls.put("homestra_ad", () -> client.homestraAd(HomestraAdParams.builder().query("https://homestra.com/property/charming-4-bedroom-stone-house-with-historic-towers-in-idyllic-french-village/").build()));
    calls.put("homestra_search", () -> client.homestraSearch(HomestraSearchParams.builder().query("https://homestra.com/list/houses-for-sale/?maximum-price=900000&minimum-price=75000&page=1").build()));
    calls.put("housingwire_article", () -> client.housingwireArticle(HousingwireArticleParams.builder().query("https://www.housingwire.com/articles/2026-mega-brokerages-ma/").build()));
    calls.put("housingwire_search", () -> client.housingwireSearch(HousingwireSearchParams.builder().build()));
    calls.put("hrdive_article", () -> client.hrdiveArticle(HrdiveArticleParams.builder().query("https://www.hrdive.com/news/employees-are-staying-at-their-jobs-longer-as-hiring-and-quitting-slow/876444/").build()));
    calls.put("hrdive_search", () -> client.hrdiveSearch(HrdiveSearchParams.builder().build()));
    calls.put("huffpost_article", () -> client.huffpostArticle(HuffpostArticleParams.builder().query("https://www.huffpost.com/entry/2026-tv-shows-movies-trailers_l_695d5381e4b0b1914ed1ce5b/liveblog_6ace7c52e4b0649434791616").build()));
    calls.put("huffpost_search", () -> client.huffpostSearch(HuffpostSearchParams.builder().build()));
    calls.put("huggingface_model", () -> client.huggingfaceModel(HuggingfaceModelParams.builder().query("google-bert/bert-base-uncased").build()));
    calls.put("huggingface_search", () -> client.huggingfaceSearch(HuggingfaceSearchParams.builder().query("bert").build()));
    calls.put("huuto_ad", () -> client.huutoAd(HuutoAdParams.builder().query("https://www.huuto.net/kohteet/kiss-kirja/655226938").build()));
    calls.put("huuto_search", () -> client.huutoSearch(HuutoSearchParams.builder().query("kirja").build()));
    calls.put("idealista_property", () -> client.idealistaProperty(IdealistaPropertyParams.builder().query("https://www.idealista.com/fr/inmueble/111463799/").build()));
    calls.put("idealista_provinces", () -> client.idealistaProvinces(IdealistaProvincesParams.builder().build()));
    calls.put("idealista_search", () -> client.idealistaSearch(IdealistaSearchParams.builder().query("https://www.idealista.com/venta-viviendas/barcelona/ciutat-vella/la-barceloneta/").build()));
    calls.put("idealo_product", () -> client.idealoProduct(IdealoProductParams.builder().query("https://www.idealo.es/precios/205227870/asics-novablast-5-1011b974.html").build()));
    calls.put("idealo_search", () -> client.idealoSearch(IdealoSearchParams.builder().query("maison").build()));
    calls.put("ign_article", () -> client.ignArticle(IgnArticleParams.builder().query("https://fr.ign.com/fortnite/94511/fortnite-infinite-lance-un-nouvelle-ere-avec-des-changements-majeurs-au-gameplay-presentes-dans-le-t").build()));
    calls.put("ign_search", () -> client.ignSearch(IgnSearchParams.builder().build()));
    calls.put("ikea_product", () -> client.ikeaProduct(IkeaProductParams.builder().query("https://www.ikea.com/fr/fr/p/gladhoejden-bureau-assis-debout-blanc-30493939/").build()));
    calls.put("ikea_search", () -> client.ikeaSearch(IkeaSearchParams.builder().query("https://www.ikea.com/fr/fr/search/?q=meuble").build()));
    calls.put("immobilienscout24_property", () -> client.immobilienscout24Property(Immobilienscout24PropertyParams.builder().query("168052908").build()));
    calls.put("immobilienscout24_search", () -> client.immobilienscout24Search(Immobilienscout24SearchParams.builder().query("berlin/berlin").build()));
    calls.put("immoscout24ch_search", () -> client.immoscout24chSearch(Immoscout24chSearchParams.builder().query("zurich").build()));
    calls.put("immowelt_property", () -> client.immoweltProperty(ImmoweltPropertyParams.builder().query("https://www.immowelt.de/expose/65de0309-bf41-48ce-86fd-6a3441fd0487").build()));
    calls.put("immowelt_search", () -> client.immoweltSearch(ImmoweltSearchParams.builder().query("https://www.immowelt.de/suche/mieten/wohnung/deutschland/ad02de1").build()));
    calls.put("imoveisweb_property", () -> client.imoveiswebProperty(ImoveiswebPropertyParams.builder().query("https://www.imoveisweb.com.br/imoveis/casas/3151/").build()));
    calls.put("imoveisweb_search", () -> client.imoveiswebSearch(ImoveiswebSearchParams.builder().query("casas").build()));
    calls.put("indeed_company_info", () -> client.indeedCompanyInfo(IndeedCompanyInfoParams.builder().query("Proman-1").build()));
    calls.put("indeed_company_search", () -> client.indeedCompanySearch(IndeedCompanySearchParams.builder().query("airbus").build()));
    calls.put("indeed_job_info", () -> client.indeedJobInfo(IndeedJobInfoParams.builder().query("585181841cb618e0").build()));
    calls.put("indeed_job_salary", () -> client.indeedJobSalary(IndeedJobSalaryParams.builder().query("ingénieur-etudes-et-développement").build()));
    calls.put("indeed_job_search", () -> client.indeedJobSearch(IndeedJobSearchParams.builder().query("developpeur python").build()));
    calls.put("independent_article", () -> client.independentArticle(IndependentArticleParams.builder().query("https://www.independent.co.uk/sport/football/man-city-guilty-verdict-appeal-premier-league-full-decision-b3097547.html").build()));
    calls.put("independent_search", () -> client.independentSearch(IndependentSearchParams.builder().build()));
    calls.put("indiehackers_product", () -> client.indiehackersProduct(IndiehackersProductParams.builder().query("bannerbear").build()));
    calls.put("indiehackers_search", () -> client.indiehackersSearch(IndiehackersSearchParams.builder().query("bannerbear").build()));
    calls.put("inet_product", () -> client.inetProduct(InetProductParams.builder().query("4306287. A search link returns 400.").build()));
    calls.put("inet_search", () -> client.inetSearch(InetSearchParams.builder().query("test").build()));
    calls.put("inkstick_article", () -> client.inkstickArticle(InkstickArticleParams.builder().query("https://inkstickmedia.com/behind-the-persistent-myth-of-the-us-armys-patriot-missiles/").build()));
    calls.put("inkstick_search", () -> client.inkstickSearch(InkstickSearchParams.builder().build()));
    calls.put("inman_article", () -> client.inmanArticle(InmanArticleParams.builder().query("https://www.inman.com").build()));
    calls.put("inman_search", () -> client.inmanSearch(InmanSearchParams.builder().build()));
    calls.put("inmuebles24_ad", () -> client.inmuebles24Ad(Inmuebles24AdParams.builder().query("https://www.inmuebles24.com/propiedades/clasificado/veclapin-pent-house-venta-col.-polanco-iv-seccion-148665811.html").build()));
    calls.put("inmuebles24_search", () -> client.inmuebles24Search(Inmuebles24SearchParams.builder().query("departamentos en venta en ciudad de mexico").build()));
    calls.put("insideclimatenews_article", () -> client.insideclimatenewsArticle(InsideclimatenewsArticleParams.builder().query("https://insideclimatenews.org/news/06122026/plastic-waste-burning-pollution/").build()));
    calls.put("insideclimatenews_search", () -> client.insideclimatenewsSearch(InsideclimatenewsSearchParams.builder().build()));
    calls.put("instagram_post_info", () -> client.instagramPostInfo(InstagramPostInfoParams.builder().query("https://www.instagram.com/p/CshTQQlMGMl").build()));
    calls.put("instagram_user_info", () -> client.instagramUserInfo(InstagramUserInfoParams.builder().query("https://www.instagram.com/example-user/").build()));
    calls.put("intermarche_product", () -> client.intermarcheProduct(IntermarcheProductParams.builder().query("https://www.intermarche.com/produit/flan-patissier-cuit-&-dore-au-four/3250391522828").shopId("11301").build()));
    calls.put("intermarche_search", () -> client.intermarcheSearch(IntermarcheSearchParams.builder().query("lait").shopId("11301").build()));
    calls.put("intersport_product", () -> client.intersportProduct(IntersportProductParams.builder().query("https://www.intersport.fr/blancetvert-chaussures_de_running_homme_pegasus_plus2-nike-p-IM2541~VZE/").build()));
    calls.put("intersport_search", () -> client.intersportSearch(IntersportSearchParams.builder().query("nike").build()));
    calls.put("jamesedition_property", () -> client.jameseditionProperty(JameseditionPropertyParams.builder().query("test").build()));
    calls.put("jamesedition_search", () -> client.jameseditionSearch(JameseditionSearchParams.builder().query("villa").build()));
    calls.put("jeuneafrique_article", () -> client.jeuneafriqueArticle(JeuneafriqueArticleParams.builder().query("https://www.jeuneafrique.com/1868187/politique/sahel-pourquoi-neuf-pays-europeens-veulent-renouer-avec-laes-contre-lavis-de-paris/").build()));
    calls.put("jeuneafrique_search", () -> client.jeuneafriqueSearch(JeuneafriqueSearchParams.builder().build()));
    calls.put("jeuxvideo_article", () -> client.jeuxvideoArticle(JeuxvideoArticleParams.builder().query("https://www.jeuxvideo.com/news/2115685/carte-gta-6-quelle-interactive-map-de-vice-city-et-de-leonida-utiliser.htm").build()));
    calls.put("jeuxvideo_search", () -> client.jeuxvideoSearch(JeuxvideoSearchParams.builder().build()));
    calls.put("jobs", () -> client.jobs(JobsParams.builder().id("test").build()));
    calls.put("jofogas_ad", () -> client.jofogasAd(JofogasAdParams.builder().query("https://www.jofogas.hu/budapest/Iphone_Duo___A_Legnagyobb_Tarhely_2TB_Az_1_TB_Aron______Garancia_Feher_162867450.htm").build()));
    calls.put("jofogas_search", () -> client.jofogasSearch(JofogasSearchParams.builder().query("iphone").build()));
    calls.put("joybuy_product", () -> client.joybuyProduct(JoybuyProductParams.builder().query("test").build()));
    calls.put("joybuy_search", () -> client.joybuySearch(JoybuySearchParams.builder().query("test").build()));
    calls.put("kffhealthnews_article", () -> client.kffhealthnewsArticle(KffhealthnewsArticleParams.builder().query("https://kffhealthnews.org/news/mifepristone-medication-abortion-pill-trump-fda/").build()));
    calls.put("kffhealthnews_search", () -> client.kffhealthnewsSearch(KffhealthnewsSearchParams.builder().build()));
    calls.put("kick_user_info", () -> client.kickUserInfo(KickUserInfoParams.builder().query("https://kick.com/example-user").build()));
    calls.put("kijiji_ad", () -> client.kijijiAd(KijijiAdParams.builder().query("https://www.kijiji.ca/v-cell-phone-accessories/city-of-toronto/nateroso-iphone-16-case-cute-bear-honey-design/1745477275").build()));
    calls.put("kijiji_search", () -> client.kijijiSearch(KijijiSearchParams.builder().query("https://www.kijiji.ca/b-bikes/city-of-toronto/c644l1700273").build()));
    calls.put("kleinanzeigen_ad", () -> client.kleinanzeigenAd(KleinanzeigenAdParams.builder().query("https://www.kleinanzeigen.de/s-anzeige/luftpumpe-minipumpe-fahrrad/3597539896-217-15395").build()));
    calls.put("kleinanzeigen_search", () -> client.kleinanzeigenSearch(KleinanzeigenSearchParams.builder().query("fahrrad").build()));
    calls.put("komplett_product", () -> client.komplettProduct(KomplettProductParams.builder().query("https://www.komplett.no/product/1343855/mobil-tablets-klokker/mobiltelefoner/iphone-18-pro-256gb-burgundy").build()));
    calls.put("komplett_search", () -> client.komplettSearch(KomplettSearchParams.builder().query("iphone").build()));
    calls.put("koreaherald_article", () -> client.koreaheraldArticle(KoreaheraldArticleParams.builder().query("https://www.koreaherald.com/article/10960367").build()));
    calls.put("koreaherald_search", () -> client.koreaheraldSearch(KoreaheraldSearchParams.builder().build()));
    calls.put("kotaku_article", () -> client.kotakuArticle(KotakuArticleParams.builder().query("https://kotaku.com/queens-domain-has-the-worst-mimic-monster-ive-ever-seen-in-a-video-game-2001004200").build()));
    calls.put("kotaku_search", () -> client.kotakuSearch(KotakuSearchParams.builder().build()));
    calls.put("krebs_article", () -> client.krebsArticle(KrebsArticleParams.builder().query("https://krebsonsecurity.com/2026/12/lawmakers-probe-data-security-at-id-verification-firms/").build()));
    calls.put("krebs_search", () -> client.krebsSearch(KrebsSearchParams.builder().build()));
    calls.put("kroger_product", () -> client.krogerProduct(KrogerProductParams.builder().query("0001111040101").build()));
    calls.put("kroger_search", () -> client.krogerSearch(KrogerSearchParams.builder().query("milk").build()));
    calls.put("lacroix_article", () -> client.lacroixArticle(LacroixArticleParams.builder().query("https://www.la-croix.com/Monde/Ameriques/Le-Bresil-pays-secoue-affaires-corruption").build()));
    calls.put("lacroix_search", () -> client.lacroixSearch(LacroixSearchParams.builder().build()));
    calls.put("lamudi_ad", () -> client.lamudiAd(LamudiAdParams.builder().query("https://www.lamudi.com.ph/property/41032-73-626c638217d1-1d2a-1985488-907f-7802").build()));
    calls.put("lamudi_search", () -> client.lamudiSearch(LamudiSearchParams.builder().build()));
    calls.put("latimes_article", () -> client.latimesArticle(LatimesArticleParams.builder().query("https://www.latimes.com/world-nation/story/2026-12-06/senate-democratic-leader-chuck-schumer-wont-run-in-2028-ending-career-thats-shaped-his-party").build()));
    calls.put("latimes_search", () -> client.latimesSearch(LatimesSearchParams.builder().build()));
    calls.put("launchingnext_search", () -> client.launchingnextSearch(LaunchingnextSearchParams.builder().query("ai").build()));
    calls.put("launchingnext_startup", () -> client.launchingnextStartup(LaunchingnextStartupParams.builder().query("https://www.launchingnext.com/s/geoutil-com/199876/").build()));
    calls.put("leboncoin_ad", () -> client.leboncoinAd(LeboncoinAdParams.builder().query("3012186547").build()));
    calls.put("leboncoin_search", () -> client.leboncoinSearch(LeboncoinSearchParams.builder().query("https://www.leboncoin.fr/c/offres_d_emploi?locations=Paris_75015__48.84105_2.29926_2747").build()));
    calls.put("leboncoin_search_api", () -> client.leboncoinSearchApi(LeboncoinSearchApiParams.builder().build()));
    calls.put("lefigaro_article", () -> client.lefigaroArticle(LefigaroArticleParams.builder().query("https://immobilier.lefigaro.fr/article/notre-apport-etait-beaucoup-trop-juste-comment-ils-sont-devenus-proprietaires-sans-passer-par-les-banques-20261205").build()));
    calls.put("lefigaro_search", () -> client.lefigaroSearch(LefigaroSearchParams.builder().build()));
    calls.put("lego_product", () -> client.legoProduct(LegoProductParams.builder().query("test").build()));
    calls.put("lego_search", () -> client.legoSearch(LegoSearchParams.builder().query("test").build()));
    calls.put("lemonde_article", () -> client.lemondeArticle(LemondeArticleParams.builder().query("https://www.lemonde.fr/planete/article/2026/12/06/jo-d-hiver-2030-des-associations-de-defense-de-l-environnement-demandent-l-annulation-de-la-carte-des-sites-retenus-pour-les-epreuves_6818832_3244.html").build()));
    calls.put("lemonde_search", () -> client.lemondeSearch(LemondeSearchParams.builder().build()));
    calls.put("lenovo_product", () -> client.lenovoProduct(LenovoProductParams.builder().query("https://www.lenovo.com/fr/fr/p/workstations/thinkstationp/thinkstation-p5-gen-2-intel-tower-workstation/len102s0024").build()));
    calls.put("lenovo_search", () -> client.lenovoSearch(LenovoSearchParams.builder().query("thinkpad").build()));
    calls.put("leparisien_article", () -> client.leparisienArticle(LeparisienArticleParams.builder().query("https://www.leparisien.fr/elections/presidentielle/capitalisme-algorithmique-attaques-contre-melenchon-proportionnelle-ce-quil-faut-retenir-du-premier-grand-meeting-de-raphael-glucksmann-06-12-2026-HCNICXIUERESTI2SLLJWJ7FA4U.php").build()));
    calls.put("leparisien_search", () -> client.leparisienSearch(LeparisienSearchParams.builder().build()));
    calls.put("lequipe_article", () -> client.lequipeArticle(LequipeArticleParams.builder().query("https://www.lequipe.fr/stories/retro/2026").build()));
    calls.put("lequipe_search", () -> client.lequipeSearch(LequipeSearchParams.builder().build()));
    calls.put("leroymerlin_product", () -> client.leroymerlinProduct(LeroymerlinProductParams.builder().query("https://www.leroymerlin.fr/produits/bobine-soudure-63378273.html").build()));
    calls.put("leroymerlin_search", () -> client.leroymerlinSearch(LeroymerlinSearchParams.builder().query("perceuse").build()));
    calls.put("lesechos_article", () -> client.lesechosArticle(LesechosArticleParams.builder().query("https://www.lesechos.fr/politique-societe/politique/presidentielle-2027-philippe-attal-et-retailleau-daccord-pour-debattre-devant-les-parlementaires-la-pression-monte-sur-lisnard-2266411").build()));
    calls.put("lesechos_search", () -> client.lesechosSearch(LesechosSearchParams.builder().build()));
    calls.put("lexpress_article", () -> client.lexpressArticle(LexpressArticleParams.builder().query("https://www.lexpress.fr/monde/europe/roman-dobrokhotov-journaliste-dinvestigation-russe-je-doute-que-le-fsb-reste-entierement-loyal-a-TT4MTIPYVFGKHJ4IPTIVKJXGHA/").build()));
    calls.put("lexpress_search", () -> client.lexpressSearch(LexpressSearchParams.builder().build()));
    calls.put("lidl_product", () -> client.lidlProduct(LidlProductParams.builder().query("100397447").build()));
    calls.put("lidl_search", () -> client.lidlSearch(LidlSearchParams.builder().query("perceuse").build()));
    calls.put("linkedin_company_info", () -> client.linkedinCompanyInfo(LinkedinCompanyInfoParams.builder().build()));
    calls.put("linkedin_job_count", () -> client.linkedinJobCount(LinkedinJobCountParams.builder().build()));
    calls.put("linkedin_job_info", () -> client.linkedinJobInfo(LinkedinJobInfoParams.builder().query("https://www.linkedin.com/jobs/view/4390885746").build()));
    calls.put("linkedin_job_search", () -> client.linkedinJobSearch(LinkedinJobSearchParams.builder().build()));
    calls.put("linkedin_job_suggest", () -> client.linkedinJobSuggest(LinkedinJobSuggestParams.builder().query("Air").build()));
    calls.put("linkedin_post_info", () -> client.linkedinPostInfo(LinkedinPostInfoParams.builder().query("https://www.linkedin.com/posts/tanyalindsay_we-have-been-building-a-web3-gaming-platform-activity-7027826235833520128-m0GW").build()));
    calls.put("linkedin_product_info", () -> client.linkedinProductInfo(LinkedinProductInfoParams.builder().query("https://www.linkedin.com/products/15five").build()));
    calls.put("linkedin_profile_info", () -> client.linkedinProfileInfo(LinkedinProfileInfoParams.builder().query("https://www.linkedin.com/in/example-user").build()));
    calls.put("linkedinadlibrary_ad", () -> client.linkedinadlibraryAd(LinkedinadlibraryAdParams.builder().query("https://www.linkedin.com/ad-library/detail/1585536544").build()));
    calls.put("linkedinadlibrary_search", () -> client.linkedinadlibrarySearch(LinkedinadlibrarySearchParams.builder().build()));
    calls.put("lobs_article", () -> client.lobsArticle(LobsArticleParams.builder().query("https://www.nouvelobs.com/societe/20261206.OBS158297/telethon-crash-d-un-f-16-en-iran-bras-de-fer-entre-melenchon-et-bfmtv-les-cinq-infos-a-retenir-du-week-end.html").build()));
    calls.put("lobs_search", () -> client.lobsSearch(LobsSearchParams.builder().build()));
    calls.put("loopnet_property", () -> client.loopnetProperty(LoopnetPropertyParams.builder().query("test").build()));
    calls.put("loopnet_search", () -> client.loopnetSearch(LoopnetSearchParams.builder().query("New York, NY").build()));
    calls.put("macys_product", () -> client.macysProduct(MacysProductParams.builder().query("test").build()));
    calls.put("macys_search", () -> client.macysSearch(MacysSearchParams.builder().query("test").build()));
    calls.put("maersk_tracking", () -> client.maerskTracking(MaerskTrackingParams.builder().query("MMAU1155207").build()));
    calls.put("mango_product", () -> client.mangoProduct(MangoProductParams.builder().query("test").build()));
    calls.put("mango_search", () -> client.mangoSearch(MangoSearchParams.builder().query("test").build()));
    calls.put("manomano_product", () -> client.manomanoProduct(ManomanoProductParams.builder().query("https://www.manomano.fr/p/perceuse-visseuse-lxt-makita-18-v-3-ah-84523637?product_id=158588345").build()));
    calls.put("manomano_product_offer", () -> client.manomanoProductOffer(ManomanoProductOfferParams.builder().query("158588345").build()));
    calls.put("manomano_search", () -> client.manomanoSearch(ManomanoSearchParams.builder().query("https://www.manomano.fr/perceuse-1146").build()));
    calls.put("marianne_article", () -> client.marianneArticle(MarianneArticleParams.builder().query("https://www.marianne.net/culture/laurent-baffie-je-deteste-les-asterix-publies-apres-albert-uderzo").build()));
    calls.put("marianne_search", () -> client.marianneSearch(MarianneSearchParams.builder().build()));
    calls.put("marketingdive_article", () -> client.marketingdiveArticle(MarketingdiveArticleParams.builder().query("https://www.marketingdive.com/news/abercrombie-fitch-casts-real-life-off-campus-couple-for-holiday-campaig/876264/").build()));
    calls.put("marketingdive_search", () -> client.marketingdiveSearch(MarketingdiveSearchParams.builder().build()));
    calls.put("marktplaats_ad", () -> client.marktplaatsAd(MarktplaatsAdParams.builder().query("https://www.marktplaats.nl/v/fietsen-en-brommers/elektrische-fietsen/a1532852892-koga-e-nova-evo-pt-pro-maat-l").build()));
    calls.put("marktplaats_search", () -> client.marktplaatsSearch(MarktplaatsSearchParams.builder().query("fiets").build()));
    calls.put("mascus_ad", () -> client.mascusAd(MascusAdParams.builder().query("https://www.mascus.fr/travaux-publics/broyeur-dechets/doppstadt-ak-435-profi/hocmgmfi.html").build()));
    calls.put("mascus_search", () -> client.mascusSearch(MascusSearchParams.builder().query("https://www.mascus.be/bouw/graafmachines/be,country.html").build()));
    calls.put("mediamarkt_product", () -> client.mediamarktProduct(MediamarktProductParams.builder().query("https://www.mediamarkt.ch/fr/product/_apple-iphone-15-2203371.html").build()));
    calls.put("mediamarkt_search", () -> client.mediamarktSearch(MediamarktSearchParams.builder().query("iphone").build()));
    calls.put("mekonomen_product", () -> client.mekonomenProduct(MekonomenProductParams.builder().query("https://www.mekonomen.se/oljefilter-mahle-12669993").build()));
    calls.put("mekonomen_search", () -> client.mekonomenSearch(MekonomenSearchParams.builder().query("oljefilter").build()));
    calls.put("mercari_item", () -> client.mercariItem(MercariItemParams.builder().query("https://jp.mercari.com/item/m34774590155").build()));
    calls.put("mercari_search", () -> client.mercariSearch(MercariSearchParams.builder().query("https://japan.us.mercari.com/en/search?keyword=dz").build()));
    calls.put("microlaunch_product", () -> client.microlaunchProduct(MicrolaunchProductParams.builder().query("https://microlaunch.net/p/koru").build()));
    calls.put("microlaunch_search", () -> client.microlaunchSearch(MicrolaunchSearchParams.builder().query("notes").build()));
    calls.put("micromania_product", () -> client.micromaniaProduct(MicromaniaProductParams.builder().query("162114").build()));
    calls.put("micromania_search", () -> client.micromaniaSearch(MicromaniaSearchParams.builder().query("zelda").build()));
    calls.put("milanuncios_search", () -> client.milanunciosSearch(MilanunciosSearchParams.builder().query("bicicleta").build()));
    calls.put("mobile_ad", () -> client.mobileAd(MobileAdParams.builder().query("455111824").build()));
    calls.put("mobile_search", () -> client.mobileSearch(MobileSearchParams.builder().query("20100").build()));
    calls.put("mongabay_article", () -> client.mongabayArticle(MongabayArticleParams.builder().query("https://news.mongabay.com/short-article/2026/12/world-soil-day-sustainability-for-the-soil-that-sustains-us/").build()));
    calls.put("mongabay_search", () -> client.mongabaySearch(MongabaySearchParams.builder().build()));
    calls.put("morele_product", () -> client.moreleProduct(MoreleProductParams.builder().query("https://www.morele.net/laptop-lenovo-thinkbook-15-iil-20sm000fpb-6721152/").build()));
    calls.put("morele_search", () -> client.moreleSearch(MoreleSearchParams.builder().query("laptop").build()));
    calls.put("motherjones_article", () -> client.motherjonesArticle(MotherjonesArticleParams.builder().query("https://www.motherjones.com/environment/2026/12/war-gaming-role-playing-simulation-scenario-climate-experts-amoc-current-collapse-effects/").build()));
    calls.put("motherjones_search", () -> client.motherjonesSearch(MotherjonesSearchParams.builder().build()));
    calls.put("motor1_article", () -> client.motor1Article(Motor1ArticleParams.builder().query("https://www.motor1.com/news/817916/2027-nissan-skyline-camouflaged-prototype/").build()));
    calls.put("motor1_search", () -> client.motor1Search(Motor1SearchParams.builder().build()));
    calls.put("mrbricolage_suggest", () -> client.mrbricolageSuggest(MrbricolageSuggestParams.builder().query("marteau").build()));
    calls.put("msc_search", () -> client.mscSearch(MscSearchParams.builder().build()));
    calls.put("myntra_product", () -> client.myntraProduct(MyntraProductParams.builder().query("https://www.myntra.com/casual-shoes/hrx+by+hrithik+roshan/hrx-by-hrithik-roshan-unisex-back-to-school-shoes/29553912/buy").build()));
    calls.put("myntra_search", () -> client.myntraSearch(MyntraSearchParams.builder().query("shoes").build()));
    calls.put("nationalmortgagenews_article", () -> client.nationalmortgagenewsArticle(NationalmortgagenewsArticleParams.builder().query("https://www.nationalmortgagenews.com/opinion/2023-24-dscr-vintages-are-souring-rethink-who-services-them").build()));
    calls.put("nationalmortgagenews_search", () -> client.nationalmortgagenewsSearch(NationalmortgagenewsSearchParams.builder().build()));
    calls.put("nbcnews_article", () -> client.nbcnewsArticle(NbcnewsArticleParams.builder().query("https://www.nbcnews.com/politics/2028-election/2028-dress-rehearsal-democratic-governors-unite-point-one-president-rcna612363").build()));
    calls.put("nbcnews_search", () -> client.nbcnewsSearch(NbcnewsSearchParams.builder().build()));
    calls.put("newegg_product", () -> client.neweggProduct(NeweggProductParams.builder().query("N82E16823126188").build()));
    calls.put("newegg_search", () -> client.neweggSearch(NeweggSearchParams.builder().query("logitech keyboard").build()));
    calls.put("news24_article", () -> client.news24Article(News24ArticleParams.builder().query("https://www.news24.com/politics/ramokgopas-call-for-early-anc-conference-is-a-red-herring-her-colleagues-say-20261206-0944").build()));
    calls.put("news24_search", () -> client.news24Search(News24SearchParams.builder().build()));
    calls.put("newsweek_article", () -> client.newsweekArticle(NewsweekArticleParams.builder().query("https://www.newsweek.com/political-indoctrination-public-schools-civics-education-12795472").build()));
    calls.put("newsweek_search", () -> client.newsweekSearch(NewsweekSearchParams.builder().build()));
    calls.put("nike_product", () -> client.nikeProduct(NikeProductParams.builder().query("test").build()));
    calls.put("northdata_company", () -> client.northdataCompany(NorthdataCompanyParams.builder().query("Maison Boinaud").build()));
    calls.put("northdata_search", () -> client.northdataSearch(NorthdataSearchParams.builder().query("BMW").build()));
    calls.put("nos_article", () -> client.nosArticle(NosArticleParams.builder().query("https://nos.nl/artikel/2642570-verstappen-wint-seizoensfinale-in-abu-dhabi-dankzij-inhaalactie-in-voorlaatste-ronde").build()));
    calls.put("nos_search", () -> client.nosSearch(NosSearchParams.builder().build()));
    calls.put("novethic_article", () -> client.novethicArticle(NovethicArticleParams.builder().query("https://www.novethic.fr/environnement/transition-energetique/2050-la-france-a-les-moyens-datteindre-la-neutralite-carbone-avec-ou-sans-nouveau-nucleaire").build()));
    calls.put("novethic_search", () -> client.novethicSearch(NovethicSearchParams.builder().build()));
    calls.put("npi_provider", () -> client.npiProvider(NpiProviderParams.builder().query("test").build()));
    calls.put("npi_search", () -> client.npiSearch(NpiSearchParams.builder().build()));
    calls.put("npr_article", () -> client.nprArticle(NprArticleParams.builder().query("https://www.npr.org/2026/12/06/nx-s1-6064107/israel-new-prime-minister-eisenkot").build()));
    calls.put("npr_search", () -> client.nprSearch(NprSearchParams.builder().build()));
    calls.put("nypost_article", () -> client.nypostArticle(NypostArticleParams.builder().query("https://nypost.com/2026/12/06/us-news/new-york-sen-chuck-schumer-to-retire-in-2028-its-time-to-pass-the-torch/").build()));
    calls.put("nypost_search", () -> client.nypostSearch(NypostSearchParams.builder().build()));
    calls.put("oceanio_search", () -> client.oceanioSearch(OceanioSearchParams.builder().query("google.com").build()));
    calls.put("offerup_search", () -> client.offerupSearch(OfferupSearchParams.builder().query("bike").build()));
    calls.put("olx_ad", () -> client.olxAd(OlxAdParams.builder().query("https://sp.olx.com.br/grande-campinas/games/consoles-de-video-game/playstation-2-fat-destrav-lindo-leitor-novo-1553134354").build()));
    calls.put("olx_search", () -> client.olxSearch(OlxSearchParams.builder().query("playstation 2").build()));
    calls.put("openhunts_product", () -> client.openhuntsProduct(OpenhuntsProductParams.builder().query("ai-agents-marketplace").build()));
    calls.put("openhunts_search", () -> client.openhuntsSearch(OpenhuntsSearchParams.builder().query("https://openhunts.com/").build()));
    calls.put("opisto_product", () -> client.opistoProduct(OpistoProductParams.builder().query("https://www.opisto.com/es/auto/ficha-del-producto/132838597/alternador-mercedes-benz-clase-c").build()));
    calls.put("opisto_search", () -> client.opistoSearch(OpistoSearchParams.builder().query("A6421540402").build()));
    calls.put("oscaro_product", () -> client.oscaroProduct(OscaroProductParams.builder().query("https://www.oscaro.com/huile-moteur-motul-102208-15213891-1862-p").build()));
    calls.put("oscaro_search", () -> client.oscaroSearch(OscaroSearchParams.builder().query("moteur ai").build()));
    calls.put("ouestfrance_article", () -> client.ouestfranceArticle(OuestfranceArticleParams.builder().query("https://www.ouest-france.fr/leditiondusoir/2026-12-04/comment-fabrique-t-on-le-sucre-on-a-visite-l-une-des-19-usines-francaises-voici-les-secrets-d-une-recette-inchangee-depuis-200-ans-2089cbff-84ff-4c2f-b57a-4768c710c90d").build()));
    calls.put("ouestfrance_search", () -> client.ouestfranceSearch(OuestfranceSearchParams.builder().build()));
    calls.put("ovoko_ad", () -> client.ovokoAd(OvokoAdParams.builder().query("https://rrr.lt/en/used-part/gak17092-17427526824-bmw-5-e60-e61-electric-radiator-cooling-fan").build()));
    calls.put("ovoko_search", () -> client.ovokoSearch(OvokoSearchParams.builder().query("https://rrr.lt/en/search?q=17427526824").build()));
    calls.put("owler_company_info", () -> client.owlerCompanyInfo(OwlerCompanyInfoParams.builder().query("https://owler.com/company/tesla").build()));
    calls.put("owler_search", () -> client.owlerSearch(OwlerSearchParams.builder().query("tesla").build()));
    calls.put("pagesjaunes_page_info", () -> client.pagesjaunesPageInfo(PagesjaunesPageInfoParams.builder().query("https://www.pagesjaunes.fr/pros/56824689").build()));
    calls.put("pagesjaunes_search", () -> client.pagesjaunesSearch(PagesjaunesSearchParams.builder().query("https://www.pagesjaunes.fr/annuaire/chercherlespros?quoiqui=Dentiste&ou=Toulouse+(31000)&univers=pagesjaunes&idOu=").build()));
    calls.put("patreon_profile_info", () -> client.patreonProfileInfo(PatreonProfileInfoParams.builder().query("https://www.patreon.com/example-user").build()));
    calls.put("patreon_search", () -> client.patreonSearch(PatreonSearchParams.builder().query("creator").build()));
    calls.put("pcgamer_article", () -> client.pcgamerArticle(PcgamerArticleParams.builder().query("https://www.pcgamer.com/black-friday-gaming-pc-deals/").build()));
    calls.put("pcgamer_search", () -> client.pcgamerSearch(PcgamerSearchParams.builder().build()));
    calls.put("peerlist_launch", () -> client.peerlistLaunch(PeerlistLaunchParams.builder().query("https://peerlist.io/pvkarty/project/ext-watch").build()));
    calls.put("peerlist_search", () -> client.peerlistSearch(PeerlistSearchParams.builder().query("https://peerlist.io/launchpad/2026/week/42").build()));
    calls.put("petsmart_product", () -> client.petsmartProduct(PetsmartProductParams.builder().query("https://www.petsmart.com/dog/food/dry-food/purina-pro-plan-sensitive-skin-and-stomach-dry-dog-food-adult-salmon-and-rice-formula-digestive-health-36648.html").build()));
    calls.put("petsmart_search", () -> client.petsmartSearch(PetsmartSearchParams.builder().query("dog food").build()));
    calls.put("picard_product", () -> client.picardProduct(PicardProductParams.builder().query("050314").build()));
    calls.put("picard_search", () -> client.picardSearch(PicardSearchParams.builder().query("patate douce").build()));
    calls.put("pinterest_user_info", () -> client.pinterestUserInfo(PinterestUserInfoParams.builder().query("https://www.pinterest.com/username").build()));
    calls.put("pitchbook_company_info", () -> client.pitchbookCompanyInfo(PitchbookCompanyInfoParams.builder().query("11062-99").build()));
    calls.put("pitchbook_search", () -> client.pitchbookSearch(PitchbookSearchParams.builder().query("airbus").build()));
    calls.put("pointp_product", () -> client.pointpProduct(PointpProductParams.builder().query("https://www.pointp.fr/p/platre-isolation-ite/laine-de-verre-a-souffler-thermo-loft-knauf-insulation-sac-16-A3334230").build()));
    calls.put("pointp_search", () -> client.pointpSearch(PointpSearchParams.builder().query("colle").build()));
    calls.put("polygon_article", () -> client.polygonArticle(PolygonArticleParams.builder().query("https://www.polygon.com/dnd-forgotten-realms-guide-to-the-dalelands-ed-greenwood-review-interview/").build()));
    calls.put("polygon_search", () -> client.polygonSearch(PolygonSearchParams.builder().build()));
    calls.put("poshmark_product", () -> client.poshmarkProduct(PoshmarkProductParams.builder().query("https://poshmark.com/listing/Nike-Football-Tshirt-6b1e751ace5b0aa5cc208c71").build()));
    calls.put("poshmark_search", () -> client.poshmarkSearch(PoshmarkSearchParams.builder().query("nike").build()));
    calls.put("prnewswire_article", () -> client.prnewswireArticle(PrnewswireArticleParams.builder().query("test").build()));
    calls.put("prnewswire_search", () -> client.prnewswireSearch(PrnewswireSearchParams.builder().query("apple").build()));
    calls.put("producthunt_product_info", () -> client.producthuntProductInfo(ProducthuntProductInfoParams.builder().query("https://www.producthunt.com/products/miro").build()));
    calls.put("propublica_article", () -> client.propublicaArticle(PropublicaArticleParams.builder().query("https://www.propublica.org/article/private-school-enrollment-contracts-expulsions").build()));
    calls.put("propublica_search", () -> client.propublicaSearch(PropublicaSearchParams.builder().build()));
    calls.put("proshop_product", () -> client.proshopProduct(ProshopProductParams.builder().query("3071602").build()));
    calls.put("proshop_search", () -> client.proshopSearch(ProshopSearchParams.builder().query("ssd").build()));
    calls.put("puma_product", () -> client.pumaProduct(PumaProductParams.builder().query("test").build()));
    calls.put("puma_search", () -> client.pumaSearch(PumaSearchParams.builder().query("test").build()));
    calls.put("quoka_ad", () -> client.quokaAd(QuokaAdParams.builder().query("https://www.quoka.de/anzeigen/sport-wellness/sport-fitness/fahrraeder/mountain-bikes-bmx-raeder-rennraeder/anzeige/gravelbike-scott/49fh7h091d547i8317d7g11i3e702dd2.html").build()));
    calls.put("quoka_search", () -> client.quokaSearch(QuokaSearchParams.builder().query("fahrrad").build()));
    calls.put("rappi_product", () -> client.rappiProduct(RappiProductParams.builder().query("test").build()));
    calls.put("rappi_search", () -> client.rappiSearch(RappiSearchParams.builder().query("leche").build()));
    calls.put("ratemyprofessors_professor", () -> client.ratemyprofessorsProfessor(RatemyprofessorsProfessorParams.builder().query("1064107").build()));
    calls.put("ratemyprofessors_search", () -> client.ratemyprofessorsSearch(RatemyprofessorsSearchParams.builder().query("smith").build()));
    calls.put("realestatecomau_search", () -> client.realestatecomauSearch(RealestatecomauSearchParams.builder().query("Sydney, NSW").build()));
    calls.put("realtor_property", () -> client.realtorProperty(RealtorPropertyParams.builder().query("https://www.realtor.com/realestateandhomes-detail/1492-E-57th-St_Brooklyn_NY_11234_M46117-61190").build()));
    calls.put("realtor_search", () -> client.realtorSearch(RealtorSearchParams.builder().query("https://www.realtor.com/realestateandhomes-search/New-York_NY").build()));
    calls.put("redfin_property", () -> client.redfinProperty(RedfinPropertyParams.builder().query("https://www.redfin.com/WA/Seattle/1120-8th-Ave-98101/unit-1603/home/14602?region_id=16163&region_type=6").build()));
    calls.put("redfin_search", () -> client.redfinSearch(RedfinSearchParams.builder().query("https://www.redfin.com/city/16163/WA/Seattle").build()));
    calls.put("reichelt_product", () -> client.reicheltProduct(ReicheltProductParams.builder().query("test").build()));
    calls.put("reichelt_search", () -> client.reicheltSearch(ReicheltSearchParams.builder().query("test").build()));
    calls.put("reporterre_article", () -> client.reporterreArticle(ReporterreArticleParams.builder().query("https://reporterre.net/Mais-que-veux-tu-planter-ici-apres-les-incendies-forestiers-et-habitants-debattent-de-l").build()));
    calls.put("reporterre_search", () -> client.reporterreSearch(ReporterreSearchParams.builder().build()));
    calls.put("repubblica_article", () -> client.repubblicaArticle(RepubblicaArticleParams.builder().query("https://www.repubblica.it/sport/formulauno/2026/12/06/news/verstappen_vince_gp_abu_dhabi_f1-425776641/").build()));
    calls.put("repubblica_search", () -> client.repubblicaSearch(RepubblicaSearchParams.builder().build()));
    calls.put("responsiblestatecraft_article", () -> client.responsiblestatecraftArticle(ResponsiblestatecraftArticleParams.builder().query("https://responsiblestatecraft.org/2026-brics-summit/").build()));
    calls.put("responsiblestatecraft_search", () -> client.responsiblestatecraftSearch(ResponsiblestatecraftSearchParams.builder().build()));
    calls.put("restaurantdive_article", () -> client.restaurantdiveArticle(RestaurantdiveArticleParams.builder().query("https://www.restaurantdive.com/news/value-wars-end-in-defeat-quality-competition/876304/").build()));
    calls.put("restaurantdive_search", () -> client.restaurantdiveSearch(RestaurantdiveSearchParams.builder().build()));
    calls.put("retaildive_article", () -> client.retaildiveArticle(RetaildiveArticleParams.builder().query("https://www.retaildive.com/news/rhone-tom-ford-fashion-exec-first-president-apparel-retailers-tariff-woes/876375/").build()));
    calls.put("retaildive_search", () -> client.retaildiveSearch(RetaildiveSearchParams.builder().build()));
    calls.put("reuters_article", () -> client.reutersArticle(ReutersArticleParams.builder().query("https://www.reuters.com/technology/metas-instagram-facebook-whatsapp-down-thousands-us-users-downdetector-shows-2026-12-14/").build()));
    calls.put("reuters_search", () -> client.reutersSearch(ReutersSearchParams.builder().query("instagram").build()));
    calls.put("reverb_product", () -> client.reverbProduct(ReverbProductParams.builder().query("96933467").build()));
    calls.put("reverb_search", () -> client.reverbSearch(ReverbSearchParams.builder().query("guitar").build()));
    calls.put("rexel_product", () -> client.rexelProduct(RexelProductParams.builder().query("https://www.rexel.fr/frx/HAGWXF122/p/71742449").build()));
    calls.put("rexel_search", () -> client.rexelSearch(RexelSearchParams.builder().query("prise").build()));
    calls.put("rfi_article", () -> client.rfiArticle(RfiArticleParams.builder().query("https://www.rfi.fr/en/africa/20261206-mauritius-looks-to-migrants-to-fill-jobs-as-concerns-grow-over-workers-rights").build()));
    calls.put("rfi_search", () -> client.rfiSearch(RfiSearchParams.builder().build()));
    calls.put("rightmove_property", () -> client.rightmoveProperty(RightmovePropertyParams.builder().query("https://www.rightmove.co.uk/properties/172438235").build()));
    calls.put("rightmove_search", () -> client.rightmoveSearch(RightmoveSearchParams.builder().query("Bristol").build()));
    calls.put("rockpapershotgun_article", () -> client.rockpapershotgunArticle(RockpapershotgunArticleParams.builder().query("https://www.rockpapershotgun.com/hollow-knight-silksong-walkthrough").build()));
    calls.put("rockpapershotgun_search", () -> client.rockpapershotgunSearch(RockpapershotgunSearchParams.builder().build()));
    calls.put("royalcaribbean_search", () -> client.royalcaribbeanSearch(RoyalcaribbeanSearchParams.builder().build()));
    calls.put("rsonline_product", () -> client.rsonlineProduct(RsonlineProductParams.builder().query("https://uk.rs-online.com/web/p/splice-connectors/0303327").build()));
    calls.put("rsonline_search", () -> client.rsonlineSearch(RsonlineSearchParams.builder().query("connector").build()));
    calls.put("rtbf_article", () -> client.rtbfArticle(RtbfArticleParams.builder().query("https://www.rtbf.be/article/une-detenue-lourdement-condamnee-s-est-evadee-de-la-prison-de-haren-11826073").build()));
    calls.put("rtbf_search", () -> client.rtbfSearch(RtbfSearchParams.builder().build()));
    calls.put("rts_article", () -> client.rtsArticle(RtsArticleParams.builder().query("https://www.rts.ch/info/suisse/2026/article/michael-graber-une-video-de-dispute-familiale-refait-surface-29438815.html").build()));
    calls.put("rts_search", () -> client.rtsSearch(RtsSearchParams.builder().build()));
    calls.put("rusi_article", () -> client.rusiArticle(RusiArticleParams.builder().query("https://www.rusi.org/explore-our-research/publications/insights-papers/climate-security-risks-kenya-somalia-borderlands").build()));
    calls.put("rusi_search", () -> client.rusiSearch(RusiSearchParams.builder().build()));
    calls.put("saashub_alternatives", () -> client.saashubAlternatives(SaashubAlternativesParams.builder().query("https://saashub.com/notion-alternatives").build()));
    calls.put("saashub_product", () -> client.saashubProduct(SaashubProductParams.builder().query("https://saashub.com/notion").build()));
    calls.put("saashub_search", () -> client.saashubSearch(SaashubSearchParams.builder().query("notion").build()));
    calls.put("scmp_article", () -> client.scmpArticle(ScmpArticleParams.builder().query("https://www.scmp.com/news/china/military/article/3377027/chinas-upgraded-df-17-missiles-could-reduce-us-bases-japan-ashes-report-says").build()));
    calls.put("scmp_search", () -> client.scmpSearch(ScmpSearchParams.builder().build()));
    calls.put("scotusblog_article", () -> client.scotusblogArticle(ScotusblogArticleParams.builder().query("https://www.scotusblog.com/2026/12/live-blog-on-major-second-amendment-case-for-wednesday-december-2/").build()));
    calls.put("scotusblog_search", () -> client.scotusblogSearch(ScotusblogSearchParams.builder().build()));
    calls.put("securityweek_article", () -> client.securityweekArticle(SecurityweekArticleParams.builder().query("https://www.securityweek.com/microsoft-warns-of-exploited-exchange-zero-day/").build()));
    calls.put("securityweek_search", () -> client.securityweekSearch(SecurityweekSearchParams.builder().build()));
    calls.put("seek_job", () -> client.seekJob(SeekJobParams.builder().query("test").build()));
    calls.put("seek_search", () -> client.seekSearch(SeekSearchParams.builder().query("nurse").build()));
    calls.put("seekingalpha_article", () -> client.seekingalphaArticle(SeekingalphaArticleParams.builder().query("https://seekingalpha.com/news/4679793-howard-marks-buffett-s-lasting-lesson-for-investors-is-the-discipline-to-wait").build()));
    calls.put("seekingalpha_search", () -> client.seekingalphaSearch(SeekingalphaSearchParams.builder().build()));
    calls.put("seloger_agency", () -> client.selogerAgency(SelogerAgencyParams.builder().query("M4CABaoTPq6s1B6LAoxZ5n").build()));
    calls.put("seloger_agency_rent", () -> client.selogerAgencyRent(SelogerAgencyRentParams.builder().query("7RznN5meLVFjnybjBiLYAD").build()));
    calls.put("seloger_agency_sale", () -> client.selogerAgencySale(SelogerAgencySaleParams.builder().query("7RznN5meLVFjnybjBiLYAD").build()));
    calls.put("seloger_property", () -> client.selogerProperty(SelogerPropertyParams.builder().query("https://www.seloger.com/annonce/achat/nouvelle-aquitaine/gironde-33/bordeaux-33000/26681SW32D46").build()));
    calls.put("seloger_search", () -> client.selogerSearch(SelogerSearchParams.builder().query("https://www.seloger.com/classified-search?distributionTypes=Buy&estateTypes=House,Apartment&locations=AD08FR13100").build()));
    calls.put("sephora_product", () -> client.sephoraProduct(SephoraProductParams.builder().query("https://www.sephora.fr/p/midnight-espresso---eau-de-parfum-au-cafe-831955.html").build()));
    calls.put("sephora_search", () -> client.sephoraSearch(SephoraSearchParams.builder().query("mascara").build()));
    calls.put("shein_product", () -> client.sheinProduct(SheinProductParams.builder().query("https://us.shein.com/Aloruh-Women-s-Elegant-Halter-Neck-Tie-Mini-Dress-p-564689578.html").build()));
    calls.put("shein_search", () -> client.sheinSearch(SheinSearchParams.builder().query("dress").build()));
    calls.put("shophouzz_product", () -> client.shophouzzProduct(ShophouzzProductParams.builder().query("https://shophouzz.com/products/burke-counter-stool-cognac-vegan-leather-white-oak-veneer-metal-dowel-prvw-vr-186041078").build()));
    calls.put("shopify_apps", () -> client.shopifyApps(ShopifyAppsParams.builder().query("https://apps.shopify.com/judgeme").build()));
    calls.put("shopify_catalog", () -> client.shopifyCatalog(ShopifyCatalogParams.builder().query("https://www.decathlon.com").build()));
    calls.put("shopify_collections", () -> client.shopifyCollections(ShopifyCollectionsParams.builder().query("https://www.decathlon.com").build()));
    calls.put("shopify_product", () -> client.shopifyProduct(ShopifyProductParams.builder().query("https://www.decathlon.com/products/simond-backpacking-sleeping-bag-mt500-41-f-synthetic-346446").build()));
    calls.put("si_article", () -> client.siArticle(SiArticleParams.builder().query("https://www.si.com/college-football/2026-cfp-expert-predictions-every-matchup-in-bracket").build()));
    calls.put("si_search", () -> client.siSearch(SiSearchParams.builder().build()));
    calls.put("similarweb_domain", () -> client.similarwebDomain(SimilarwebDomainParams.builder().query("google.com").build()));
    calls.put("similarweb_search", () -> client.similarwebSearch(SimilarwebSearchParams.builder().query("google.com").build()));
    calls.put("skruvat_product", () -> client.skruvatProduct(SkruvatProductParams.builder().query("https://www.skruvat.se/reservdelar/filter-service/oljefilter/oljefilter-p1183559").build()));
    calls.put("skruvat_search", () -> client.skruvatSearch(SkruvatSearchParams.builder().query("oljefilter").build()));
    calls.put("slate_article", () -> client.slateArticle(SlateArticleParams.builder().query("https://slate.com/life/2026/12/sex-gay-male-husband-grindr-bdsm-dom-sub.html").build()));
    calls.put("slate_search", () -> client.slateSearch(SlateSearchParams.builder().build()));
    calls.put("smh_article", () -> client.smhArticle(SmhArticleParams.builder().query("https://www.smh.com.au/politics/federal/rabbi-says-bondi-hanukkah-event-has-global-significance-as-crowds-gather-20261206-p61k65.html").build()));
    calls.put("smh_search", () -> client.smhSearch(SmhSearchParams.builder().build()));
    calls.put("snapeda_product", () -> client.snapedaProduct(SnapedaProductParams.builder().query("CYPD3175-24LQXQ/Cypress Semiconductor").build()));
    calls.put("snapeda_search", () -> client.snapedaSearch(SnapedaSearchParams.builder().query("USB Type C").build()));
    calls.put("spiegel_article", () -> client.spiegelArticle(SpiegelArticleParams.builder().query("https://www.spiegel.de/ausland/polen-drei-jahrzehnte-dauerboom-frueher-osten-heute-westen-a-704b1cd4-fa78-40e1-bab5-e1d8acd855c7").build()));
    calls.put("spiegel_search", () -> client.spiegelSearch(SpiegelSearchParams.builder().build()));
    calls.put("stadiumgoods_product", () -> client.stadiumgoodsProduct(StadiumgoodsProductParams.builder().query("test").build()));
    calls.put("starbucks_menu", () -> client.starbucksMenu(StarbucksMenuParams.builder().build()));
    calls.put("starbucks_product", () -> client.starbucksProduct(StarbucksProductParams.builder().query("418/hot").build()));
    calls.put("starbucks_search", () -> client.starbucksSearch(StarbucksSearchParams.builder().build()));
    calls.put("statnews_article", () -> client.statnewsArticle(StatnewsArticleParams.builder().query("https://www.statnews.com/2026/12/04/school-vaccine-exemptions-supreme-court-rejects-vaccine-mandate-challenge/").build()));
    calls.put("statnews_search", () -> client.statnewsSearch(StatnewsSearchParams.builder().build()));
    calls.put("stats", () -> client.stats(StatsParams.builder().build()));
    calls.put("steam_product", () -> client.steamProduct(SteamProductParams.builder().query("test").build()));
    calls.put("steam_search", () -> client.steamSearch(SteamSearchParams.builder().query("test").build()));
    calls.put("stockx_product", () -> client.stockxProduct(StockxProductParams.builder().query("nike-air-max-1-travis-scott-wheat").build()));
    calls.put("stockx_search", () -> client.stockxSearch(StockxSearchParams.builder().query("Air Jordan Retro").build()));
    calls.put("stockx_trends", () -> client.stockxTrends(StockxTrendsParams.builder().query("sneakers").build()));
    calls.put("straitstimes_article", () -> client.straitstimesArticle(StraitstimesArticleParams.builder().query("https://www.straitstimes.com/singapore/singapore-and-oman-upgrade-mutual-diplomatic-representation").build()));
    calls.put("straitstimes_search", () -> client.straitstimesSearch(StraitstimesSearchParams.builder().build()));
    calls.put("stubhub_event", () -> client.stubhubEvent(StubhubEventParams.builder().query("test").build()));
    calls.put("stubhub_search", () -> client.stubhubSearch(StubhubSearchParams.builder().query("nba").build()));
    calls.put("subito_ad", () -> client.subitoAd(SubitoAdParams.builder().query("https://www.subito.it/telefonia/iphone-6s-trento-671714560.htm").build()));
    calls.put("subito_search", () -> client.subitoSearch(SubitoSearchParams.builder().query("iphone").build()));
    calls.put("supplychaindive_article", () -> client.supplychaindiveArticle(SupplychaindiveArticleParams.builder().query("https://www.supplychaindive.com/news/shippers-aim-to-scale-transport-provider-networks-in-2027/876180/").build()));
    calls.put("supplychaindive_search", () -> client.supplychaindiveSearch(SupplychaindiveSearchParams.builder().build()));
    calls.put("taaft_search", () -> client.taaftSearch(TaaftSearchParams.builder().query("writing").build()));
    calls.put("taaft_tool", () -> client.taaftTool(TaaftToolParams.builder().query("https://theresanaiforthat.com/ai/chatgpt/").build()));
    calls.put("target_product", () -> client.targetProduct(TargetProductParams.builder().query("17457624").build()));
    calls.put("target_search", () -> client.targetSearch(TargetSearchParams.builder().query("shampoo").build()));
    calls.put("tdlr_license", () -> client.tdlrLicense(TdlrLicenseParams.builder().query("test").build()));
    calls.put("tdlr_search", () -> client.tdlrSearch(TdlrSearchParams.builder().build()));
    calls.put("techcrunch_article", () -> client.techcrunchArticle(TechcrunchArticleParams.builder().query("https://techcrunch.com/2026/12/05/openai-and-anthropic-say-newfound-cryptography-vulnerabilities-arent-an-immediate-threat/").build()));
    calls.put("techcrunch_search", () -> client.techcrunchSearch(TechcrunchSearchParams.builder().build()));
    calls.put("ted_notice", () -> client.tedNotice(TedNoticeParams.builder().query("30-2026").build()));
    calls.put("ted_search", () -> client.tedSearch(TedSearchParams.builder().build()));
    calls.put("thalia_product", () -> client.thaliaProduct(ThaliaProductParams.builder().query("A1074644377").build()));
    calls.put("thalia_search", () -> client.thaliaSearch(ThaliaSearchParams.builder().query("Harry Potter").build()));
    calls.put("thansen_product", () -> client.thansenProduct(ThansenProductParams.builder().query("https://www.thansen.dk/bil/reservedele/oliefilter/oliefilter/n-241938308/pn-241184421").build()));
    calls.put("thansen_search", () -> client.thansenSearch(ThansenSearchParams.builder().query("oliefilter").build()));
    calls.put("theconversation_article", () -> client.theconversationArticle(TheconversationArticleParams.builder().query("https://theconversation.com/augmenter-le-nombre-de-satellites-en-orbite-suffit-il-a-ameliorer-nos-connexions-295991").build()));
    calls.put("theconversation_search", () -> client.theconversationSearch(TheconversationSearchParams.builder().build()));
    calls.put("thediplomat_article", () -> client.thediplomatArticle(ThediplomatArticleParams.builder().query("https://thediplomat.com/2026/12/what-australians-think-about-china-and-the-us/").build()));
    calls.put("thediplomat_search", () -> client.thediplomatSearch(ThediplomatSearchParams.builder().build()));
    calls.put("thefork_restaurant", () -> client.theforkRestaurant(TheforkRestaurantParams.builder().query("https://www.thefork.fr/restaurant/salamboo-amilkar-r10892#date=2026-12-15&rankedBy=SEARCH_ENGINE").build()));
    calls.put("thefork_search", () -> client.theforkSearch(TheforkSearchParams.builder().query("https://www.thefork.fr/search?cityId=529135&date=2026-12-15&hour=660&partySize=8&timezone=Europe%2FParis").build()));
    calls.put("theguardian_article", () -> client.theguardianArticle(TheguardianArticleParams.builder().query("https://www.theguardian.com/world/2026/dec/05/russian-drones-target-people-gathering-round-christmas-tree-in-zaporizhzhia").build()));
    calls.put("theguardian_search", () -> client.theguardianSearch(TheguardianSearchParams.builder().build()));
    calls.put("thehackernews_article", () -> client.thehackernewsArticle(ThehackernewsArticleParams.builder().query("https://thehackernews.com/2026/12/patchwork-hackers-target-123.html").build()));
    calls.put("thehackernews_search", () -> client.thehackernewsSearch(ThehackernewsSearchParams.builder().build()));
    calls.put("thehill_article", () -> client.thehillArticle(ThehillArticleParams.builder().query("https://thehill.com/homenews/administration/6260680-rubio-quietly-aligns-with-china-hawks-as-nvidia-scandal-splits-trump-world/").build()));
    calls.put("thehill_search", () -> client.thehillSearch(ThehillSearchParams.builder().build()));
    calls.put("thehindu_article", () -> client.thehinduArticle(ThehinduArticleParams.builder().query("https://www.thehindu.com/infographics/2026-12-03/disability-questions-in-indian-census-history-rpwd-act/index.html").build()));
    calls.put("thehindu_search", () -> client.thehinduSearch(ThehinduSearchParams.builder().build()));
    calls.put("theintercept_article", () -> client.theinterceptArticle(TheinterceptArticleParams.builder().query("https://theintercept.com/2026/12/06/secret-grand-jury-fergie-chambers-gaza/").build()));
    calls.put("theintercept_search", () -> client.theinterceptSearch(TheinterceptSearchParams.builder().build()));
    calls.put("therealdeal_article", () -> client.therealdealArticle(TherealdealArticleParams.builder().query("https://therealdeal.com/national/2026/12/05/housing-notes-your-mortgage-rate-has-a-hyperscaler-problem/").build()));
    calls.put("therealdeal_search", () -> client.therealdealSearch(TherealdealSearchParams.builder().build()));
    calls.put("therecord_article", () -> client.therecordArticle(TherecordArticleParams.builder().query("https://therecord.media/news/influence-operations").build()));
    calls.put("therecord_search", () -> client.therecordSearch(TherecordSearchParams.builder().build()));
    calls.put("theverge_article", () -> client.thevergeArticle(ThevergeArticleParams.builder().query("https://www.theverge.com/tech/1050996/framework-laptop-12-fedora-linux-intel-wildcat-lake-8gb-review").build()));
    calls.put("theverge_search", () -> client.thevergeSearch(ThevergeSearchParams.builder().build()));
    calls.put("thomasnet_company", () -> client.thomasnetCompany(ThomasnetCompanyParams.builder().query("https://www.thomasnet.com/company/zepole-supply-co-20088400/profile").build()));
    calls.put("thomasnet_search", () -> client.thomasnetSearch(ThomasnetSearchParams.builder().query("https://www.thomasnet.com/suppliers/search?searchterm=Table+Forks").build()));
    calls.put("ticketmaster_event", () -> client.ticketmasterEvent(TicketmasterEventParams.builder().query("test").build()));
    calls.put("ticketmaster_search", () -> client.ticketmasterSearch(TicketmasterSearchParams.builder().query("jazz").build()));
    calls.put("tiktok_post_info", () -> client.tiktokPostInfo(TiktokPostInfoParams.builder().query("https://www.tiktok.com/@oddanimalspecimens/video/7198206283571285294").build()));
    calls.put("tiktok_user_info", () -> client.tiktokUserInfo(TiktokUserInfoParams.builder().query("oddanimalspecimens").build()));
    calls.put("tiktoktopads_ad", () -> client.tiktoktopadsAd(TiktoktopadsAdParams.builder().query("https://ads.tiktok.com/business/creativecenter/topads/7686267188656750612/pc/en?period=30").build()));
    calls.put("tiktoktopads_search", () -> client.tiktoktopadsSearch(TiktoktopadsSearchParams.builder().build()));
    calls.put("time_article", () -> client.timeArticle(TimeArticleParams.builder().query("https://time.com/article/2026/12/06/chuck-schumer-to-retire-in-2028-after-nearly-five-decades-in-congress/").build()));
    calls.put("time_search", () -> client.timeSearch(TimeSearchParams.builder().build()));
    calls.put("timesofindia_article", () -> client.timesofindiaArticle(TimesofindiaArticleParams.builder().query("https://timesofindia.indiatimes.com").build()));
    calls.put("timesofindia_search", () -> client.timesofindiaSearch(TimesofindiaSearchParams.builder().build()));
    calls.put("tinylaunch_product", () -> client.tinylaunchProduct(TinylaunchProductParams.builder().query("35667-demoly").build()));
    calls.put("tinylaunch_search", () -> client.tinylaunchSearch(TinylaunchSearchParams.builder().query("https://tinylaunch.com/").build()));
    calls.put("tori_ad", () -> client.toriAd(ToriAdParams.builder().query("https://www.tori.fi/recommerce/forsale/item/48144933").build()));
    calls.put("tori_search", () -> client.toriSearch(ToriSearchParams.builder().query("pyora").build()));
    calls.put("tradeaplane_listing", () -> client.tradeaplaneListing(TradeaplaneListingParams.builder().query("https://www.trade-a-plane.com/search?category_level1=Piston+Engine&make=ROLLS+ROYCE&model=PACKARD+V-1650&listing_id=2419556&s-type=engine").build()));
    calls.put("tradeaplane_search", () -> client.tradeaplaneSearch(TradeaplaneSearchParams.builder().query("rol").build()));
    calls.put("tradera_ad", () -> client.traderaAd(TraderaAdParams.builder().query("https://www.tradera.com/item/340775/763632389/fonsterlampa-taklampa-med-dekorativ-led-lampa-och-massingsfargad-sockel").build()));
    calls.put("tradera_search", () -> client.traderaSearch(TraderaSearchParams.builder().query("lampa").build()));
    calls.put("trustpilot_company_info", () -> client.trustpilotCompanyInfo(TrustpilotCompanyInfoParams.builder().query("https://www.trustpilot.com/review/nordvpn.com").build()));
    calls.put("tutti_ad", () -> client.tuttiAd(TuttiAdParams.builder().query("https://www.tutti.ch/de/vi/84727304").build()));
    calls.put("tutti_search", () -> client.tuttiSearch(TuttiSearchParams.builder().query("https://www.tutti.ch/de/q/e-bike-velos/Ak6ZFLUJpa2WoYmljeWNsZXOUwMDAwA").build()));
    calls.put("tweedehands_ad", () -> client.tweedehandsAd(TweedehandsAdParams.builder().query("https://www.2dehands.be/v/fietsen-en-brommers/fietsen-heren-herenfietsen/a168270333-mechanische-fiets-stevens-esprit-56").build()));
    calls.put("tweedehands_search", () -> client.tweedehandsSearch(TweedehandsSearchParams.builder().query("fiets").build()));
    calls.put("uneed_alternatives", () -> client.uneedAlternatives(UneedAlternativesParams.builder().query("https://www.uneed.best/alternatives/product-hunt").build()));
    calls.put("uneed_product", () -> client.uneedProduct(UneedProductParams.builder().query("https://www.uneed.best/tool/clipory").build()));
    calls.put("uneed_search", () -> client.uneedSearch(UneedSearchParams.builder().query("https://www.uneed.best/").build()));
    calls.put("uniqlo_product", () -> client.uniqloProduct(UniqloProductParams.builder().query("test").build()));
    calls.put("untappd_beer", () -> client.untappdBeer(UntappdBeerParams.builder().query("4509").build()));
    calls.put("untappd_search", () -> client.untappdSearch(UntappdSearchParams.builder().query("ipa").build()));
    calls.put("upwork_freelancer", () -> client.upworkFreelancer(UpworkFreelancerParams.builder().query("~0123456789abcdef01").build()));
    calls.put("upwork_jobs", () -> client.upworkJobs(UpworkJobsParams.builder().query("api-development").build()));
    calls.put("upwork_services", () -> client.upworkServices(UpworkServicesParams.builder().query("mobile-apps").build()));
    calls.put("upwork_services_info", () -> client.upworkServicesInfo(UpworkServicesInfoParams.builder().query("https://www.upwork.com/services/product/development-it-mobile-app-developer-android-ios-flutter-application-hybrid-apps-1403673770703212544").build()));
    calls.put("usage", () -> client.usage());
    calls.put("usaspending_award", () -> client.usaspendingAward(UsaspendingAwardParams.builder().query("CONT_AWD_GSFC0198106DNAS526555_8000_-NONE-_-NONE-.").build()));
    calls.put("usaspending_search", () -> client.usaspendingSearch(UsaspendingSearchParams.builder().query("software. An award URL returns 400.").build()));
    calls.put("usatoday_article", () -> client.usatodayArticle(UsatodayArticleParams.builder().query("https://www.usatoday.com/story/news/nation/2026/12/06/nolan-wells-death-investigation-update/92940218007/").build()));
    calls.put("usatoday_search", () -> client.usatodaySearch(UsatodaySearchParams.builder().build()));
    calls.put("utilitydive_article", () -> client.utilitydiveArticle(UtilitydiveArticleParams.builder().query("https://www.utilitydive.com/news/2026-q3-roundup-utilities-seek-to-reassure-investors-amid-election-fallout/875726/").build()));
    calls.put("utilitydive_search", () -> client.utilitydiveSearch(UtilitydiveSearchParams.builder().build()));
    calls.put("v_20minutes_article", () -> client.v20minutesArticle(V20minutesArticleParams.builder().query("https://programme-tv.20minutes.fr/programmes/2026-12-06-france-5-1786065380/").build()));
    calls.put("v_20minutes_search", () -> client.v20minutesSearch(V20minutesSearchParams.builder().build()));
    calls.put("variety_article", () -> client.varietyArticle(VarietyArticleParams.builder().query("https://variety.com/2026/tv/news/snl-amanda-seyfried-mean-girls-elizabeth-holmes-mamma-mia-1236966990/").build()));
    calls.put("variety_search", () -> client.varietySearch(VarietySearchParams.builder().build()));
    calls.put("verkkokauppa_product", () -> client.verkkokauppaProduct(VerkkokauppaProductParams.builder().query("https://www.verkkokauppa.com/fi/product/986497/Sony-WH-1000XM6-vastamelukuulokkeet-musta").build()));
    calls.put("verkkokauppa_search", () -> client.verkkokauppaSearch(VerkkokauppaSearchParams.builder().query("sony").build()));
    calls.put("vestiairecollective_product", () -> client.vestiairecollectiveProduct(VestiairecollectiveProductParams.builder().query("https://www.vestiairecollective.com/vetements-femme/vestes/chanel/vesteblouson-chanel-la-petite-veste-noire-en-tweed-rose-73024488.shtml").build()));
    calls.put("vestiairecollective_search", () -> client.vestiairecollectiveSearch(VestiairecollectiveSearchParams.builder().query("chanel").build()));
    calls.put("vg247_article", () -> client.vg247Article(Vg247ArticleParams.builder().query("https://www.vg247.com/ea-sports-fc-26-wonderkids-best-young-players").build()));
    calls.put("vg247_search", () -> client.vg247Search(Vg247SearchParams.builder().build()));
    calls.put("vikingcruises_search", () -> client.vikingcruisesSearch(VikingcruisesSearchParams.builder().query("Europe").build()));
    calls.put("vinted_item", () -> client.vintedItem(VintedItemParams.builder().query("https://www.vinted.com/items/9437210920-purple-prom-dress").build()));
    calls.put("vinted_search", () -> client.vintedSearch(VintedSearchParams.builder().query("nike").build()));
    calls.put("vinted_user_info", () -> client.vintedUserInfo(VintedUserInfoParams.builder().query("https://www.vinted.fr/member/123456789-username").build()));
    calls.put("virginvoyages_sailing", () -> client.virginvoyagesSailing(VirginvoyagesSailingParams.builder().query("4NKW").build()));
    calls.put("virginvoyages_search", () -> client.virginvoyagesSearch(VirginvoyagesSearchParams.builder().build()));
    calls.put("vivanuncios_ad", () -> client.vivanunciosAd(VivanunciosAdParams.builder().query("https://www.vivanuncios.com.mx/a-venta-casa-en-condominio/condominio-fuentes-del-lago/casa-en-condominio-en-condominio-fuentes-del-lago/151361871").build()));
    calls.put("vivanuncios_search", () -> client.vivanunciosSearch(VivanunciosSearchParams.builder().query("https://www.vivanuncios.com.mx/s-venta-inmuebles/aguascalientes/v1c1097l1000p1").build()));
    calls.put("vivareal_property", () -> client.vivarealProperty(VivarealPropertyParams.builder().query("https://www.vivareal.com.br/imovel/apartamento-3-quartos-brooklin-zona-sul-sao-paulo-com-garagem-186m2-venda-RS3710000-id-2776423622/").build()));
    calls.put("vivareal_search", () -> client.vivarealSearch(VivarealSearchParams.builder().query("São Paulo").build()));
    calls.put("vox_article", () -> client.voxArticle(VoxArticleParams.builder().query("https://www.vox.com/future-perfect/512970/ai-recursive-self-improvement-extinction").build()));
    calls.put("vox_search", () -> client.voxSearch(VoxSearchParams.builder().build()));
    calls.put("wallapop_ad", () -> client.wallapopAd(WallapopAdParams.builder().query("https://es.wallapop.com/item/apple-iphone-16-pro-256gb-titanio-natural-6-3-ios-1329582820").build()));
    calls.put("wallapop_search", () -> client.wallapopSearch(WallapopSearchParams.builder().query("iphone").build()));
    calls.put("walmart_product", () -> client.walmartProduct(WalmartProductParams.builder().query("138762768").build()));
    calls.put("walmart_reviews", () -> client.walmartReviews(WalmartReviewsParams.builder().query("138762768").build()));
    calls.put("walmart_search", () -> client.walmartSearch(WalmartSearchParams.builder().query("bread").build()));
    calls.put("walmart_seller", () -> client.walmartSeller(WalmartSellerParams.builder().query("11271").build()));
    calls.put("walmart_suggest", () -> client.walmartSuggest(WalmartSuggestParams.builder().query("apples").build()));
    calls.put("warontherocks_article", () -> client.warontherocksArticle(WarontherocksArticleParams.builder().query("https://warontherocks.com/the-missing-evidence-behind-hegseths-war-college-reforms/").build()));
    calls.put("warontherocks_search", () -> client.warontherocksSearch(WarontherocksSearchParams.builder().build()));
    calls.put("washingtonpost_article", () -> client.washingtonpostArticle(WashingtonpostArticleParams.builder().query("https://www.washingtonpost.com/politics/2026/12/06/schumer-says-he-will-not-seek-re-election-2028/").build()));
    calls.put("washingtonpost_search", () -> client.washingtonpostSearch(WashingtonpostSearchParams.builder().build()));
    calls.put("website_antibot", () -> client.websiteAntibot(WebsiteAntibotParams.builder().query("https://www.example.com").build()));
    calls.put("website_crawler", () -> client.websiteCrawler(WebsiteCrawlerParams.builder().query("https://example.com").build()));
    calls.put("website_email_phone_extractor", () -> client.websiteEmailPhoneExtractor(WebsiteEmailPhoneExtractorParams.builder().query("https://www.hexa.cc").build()));
    calls.put("website_rendering", () -> client.websiteRendering(WebsiteRenderingParams.builder().query("https://example.com").build()));
    calls.put("website_screenshot", () -> client.websiteScreenshot(WebsiteScreenshotParams.builder().url("https://www.amazon.com/s?k=pokemon").build()));
    calls.put("website_technology", () -> client.websiteTechnology(WebsiteTechnologyParams.builder().query("https://example.com").build()));
    calls.put("website_webunlocker", () -> client.websiteWebunlocker(WebsiteWebunlockerParams.builder().query("https://www.norauto.fr/t/pneu/w-185-h-55-r-14/ete-s/80-l-h-q.html").build()));
    calls.put("weibo_post_info", () -> client.weiboPostInfo(WeiboPostInfoParams.builder().query("test").build()));
    calls.put("weibo_search", () -> client.weiboSearch(WeiboSearchParams.builder().query("test").build()));
    calls.put("welcometothejungle_company", () -> client.welcometothejungleCompany(WelcometothejungleCompanyParams.builder().query("alan").build()));
    calls.put("welcometothejungle_search", () -> client.welcometothejungleSearch(WelcometothejungleSearchParams.builder().query("python").build()));
    calls.put("wellfound_company_info", () -> client.wellfoundCompanyInfo(WellfoundCompanyInfoParams.builder().query("https://wellfound.com/company/dataiku").build()));
    calls.put("whatnot_product", () -> client.whatnotProduct(WhatnotProductParams.builder().query("https://www.whatnot.com/listing/TGlzdGluZ05vZGU6MjcxNjExNzgxMQ==").build()));
    calls.put("whatnot_search", () -> client.whatnotSearch(WhatnotSearchParams.builder().query("pokemon").build()));
    calls.put("willhaben_ad", () -> client.willhabenAd(WillhabenAdParams.builder().query("https://www.willhaben.at/iad/kaufen-und-verkaufen/d/fahrrad-28zoll-fahrrad-city-bike-950021218/").build()));
    calls.put("willhaben_search", () -> client.willhabenSearch(WillhabenSearchParams.builder().query("fahrrad").build()));
    calls.put("worten_product", () -> client.wortenProduct(WortenProductParams.builder().query("https://www.worten.pt/produtos/protetor-solar-rosto-antimanchas-com-cor-solare-mrkean-5600954015041").build()));
    calls.put("worten_search", () -> client.wortenSearch(WortenSearchParams.builder().query("protetor solar rosto").build()));
    calls.put("x_post_info", () -> client.xPostInfo(XPostInfoParams.builder().query("https://x.com/example-user/status/0000000000000000001").build()));
    calls.put("x_profile_info", () -> client.xProfileInfo(XProfileInfoParams.builder().query("elonmusk").build()));
    calls.put("yahoo_search", () -> client.yahooSearch(YahooSearchParams.builder().query("test").build()));
    calls.put("yahoofinance_article", () -> client.yahoofinanceArticle(YahoofinanceArticleParams.builder().query("https://finance.yahoo.com/technology/article/cyberattacks-and-outages-here-are-all-of-the-major-national-disruptions-in-november-181143019.html").build()));
    calls.put("yahoofinance_search", () -> client.yahoofinanceSearch(YahoofinanceSearchParams.builder().build()));
    calls.put("yahoosports_article", () -> client.yahoosportsArticle(YahoosportsArticleParams.builder().query("https://sports.yahoo.com/mlb/article/dusty-baker-bruce-bochy-elected-to-baseball-hall-of-fame-by-contemporary-era-committee-012742945.html").build()));
    calls.put("yahoosports_search", () -> client.yahoosportsSearch(YahoosportsSearchParams.builder().build()));
    calls.put("yellowpages_business", () -> client.yellowpagesBusiness(YellowpagesBusinessParams.builder().query("https://www.yellowpages.com/los-angeles-ca/mip/anawalt-lumber-13945594?lid=1002108313121").build()));
    calls.put("yellowpages_search", () -> client.yellowpagesSearch(YellowpagesSearchParams.builder().query("https://www.yellowpages.com/los-angeles-ca/plumbers").build()));
    calls.put("yelp_business", () -> client.yelpBusiness(YelpBusinessParams.builder().query("https://www.yelp.com/biz/novela-san-francisco-2").build()));
    calls.put("yelp_reviews", () -> client.yelpReviews(YelpReviewsParams.builder().query("cX5dOMkwZ5rqWbeIJpw_Ig").build()));
    calls.put("yelp_search", () -> client.yelpSearch(YelpSearchParams.builder().query("https://www.yelp.com/search?find_desc=Cocktail+Bars&find_loc=San+Francisco%2C+CA").build()));
    calls.put("zalando_product", () -> client.zalandoProduct(ZalandoProductParams.builder().query("test").build()));
    calls.put("zalando_search", () -> client.zalandoSearch(ZalandoSearchParams.builder().query("test").build()));
    calls.put("zapimoveis_ad", () -> client.zapimoveisAd(ZapimoveisAdParams.builder().query("https://www.zapimoveis.com.br/imovel/venda-apartamento-3-quartos-mobiliado-jardim-paulista-zona-sul-sao-paulo-sp-170m2-id-2912096343/").build()));
    calls.put("zapimoveis_search", () -> client.zapimoveisSearch(ZapimoveisSearchParams.builder().query("São Paulo").build()));
    calls.put("zazzle_product", () -> client.zazzleProduct(ZazzleProductParams.builder().query("https://www.zazzle.com/branded_logo_two_tone_coffee_mug-256528848440338952.").build()));
    calls.put("zazzle_search", () -> client.zazzleSearch(ZazzleSearchParams.builder().query("coffee mug. A product URL returns 400.").build()));
    calls.put("zillow_property", () -> client.zillowProperty(ZillowPropertyParams.builder().query("https://www.zillow.com/homedetails/20-Kyle-Ct-Staten-Island-NY-10312/32361983_zpid/").build()));
    calls.put("zillow_search", () -> client.zillowSearch(ZillowSearchParams.builder().query("https://www.zillow.com/staten-island-ny/").build()));
    calls.put("zonaprop_property", () -> client.zonapropProperty(ZonapropPropertyParams.builder().query("https://www.zonaprop.com.ar/propiedades/clasificado/veclapin-venta-departamento-2-ambientes-villa-crespo-59096735.html").build()));
    calls.put("zonaprop_search", () -> client.zonapropSearch(ZonapropSearchParams.builder().query("capital federal").build()));
    calls.put("zoopla_property", () -> client.zooplaProperty(ZooplaPropertyParams.builder().query("https://www.zoopla.co.uk/to-rent/details/73119609/").build()));
    calls.put("zoopla_search", () -> client.zooplaSearch(ZooplaSearchParams.builder().query("https://www.zoopla.co.uk/for-sale/property/manchester/").build()));
    calls.put("zooplus_product", () -> client.zooplusProduct(ZooplusProductParams.builder().query("705321").build()));
    calls.put("zooplus_search", () -> client.zooplusSearch(ZooplusSearchParams.builder().query("croquettes").build()));
    calls.put("zoro_product", () -> client.zoroProduct(ZoroProductParams.builder().query("https://www.zoro.com/3m-safety-glasses-securefit-200-series-scotchgard-anti-fog-frameless-blue-temples-clear-lens-sf201sgaf-blu/i/G1937045/").build()));
    calls.put("zoro_search", () -> client.zoroSearch(ZoroSearchParams.builder().query("safety glasses").build()));
    for (Map.Entry<String, Endpoints.Endpoint> entry : Endpoints.ALL.entrySet()) {
      Runnable call = calls.get(entry.getKey());
      assertNotNull(call, entry.getKey());
      call.run();
      PiloterrTransport.Request request = transport.requests.get(transport.requests.size() - 1);
      assertEquals(
          "https://api.piloterr.com" + entry.getValue().path().replace("{id}", "test"),
          request.uri().toString().split("\\?")[0],
          entry.getKey());
      assertEquals(entry.getValue().methods().get(0), request.method(), entry.getKey());
    }
    assertEquals(Endpoints.ALL.size(), calls.size());
  }

  @Test
  void binaryResponse() {
    transport.responder = request -> new RawResponse(200, Map.of("content-type", List.of("image/png")), new byte[] {(byte) 0x89, 'P', 'N', 'G'});
    ApiResponse response = client.request("GET", "/v1/anything", Map.of());
    assertFalse(response.isJson());
    assertEquals(4, response.bytes().length);
    assertEquals("image/png", response.contentType());
  }

  @Test
  void nonJsonSuccessForJsonOperation() {
    transport.responder = request -> new RawResponse(200, Map.of("content-type", List.of("text/html")), "<html>".getBytes(StandardCharsets.UTF_8));
    assertThrows(PiloterrResponseDecodingException.class, () -> client.amazonProduct(AmazonProductParams.builder().query("B09DFCB66S").build()));
  }

  @Test
  void apiError() {
    transport.responder = request -> json(401, "{\"error\":\"Invalid API Key\"}");
    PiloterrApiException error = assertThrows(PiloterrApiException.class, () -> client.request("GET", "/v1/usage", Map.of()));
    assertEquals(401, error.status());
    assertEquals("Invalid API Key", error.getMessage());
    assertEquals("Invalid API Key", error.responseBody().get("error").asText());
  }

  @Test
  void nonJsonErrorBody() {
    transport.responder = request -> new RawResponse(502, Map.of(), "Bad gateway".getBytes(StandardCharsets.UTF_8));
    PiloterrApiException error = assertThrows(PiloterrApiException.class, () -> client.request("GET", "/v1/usage", Map.of()));
    assertEquals(502, error.status());
    assertEquals("Bad gateway", new String(error.rawResponse().body(), StandardCharsets.UTF_8));
  }

  @Test
  void transportError() {
    PiloterrClient failing = PiloterrClient.builder().apiKey("k").maxRetries(0).transport(request -> {
      throw new IOException("network down");
    }).build();
    assertThrows(PiloterrTransportException.class, () -> failing.request("GET", "/v1/usage", Map.of()));
  }

  @Test
  void decodesIntoTypes() {
    transport.responder = request -> json(200, "{\"value\":42}");
    record Payload(int value) {}
    assertEquals(42, client.request("GET", "/v1/usage", Map.of()).as(Payload.class).value());
  }

  @Test
  void retriesThenSucceeds() {
    int[] calls = {0};
    PiloterrClient flaky = PiloterrClient.builder().apiKey("k").retryDelay(java.time.Duration.ofMillis(1)).transport(request -> {
      calls[0]++;
      if (calls[0] == 1) {
        throw new IOException("reset");
      }
      if (calls[0] == 2) {
        return new RawResponse(429, Map.of("retry-after", List.of("0"), "content-type", List.of("application/json")), "{}".getBytes(StandardCharsets.UTF_8));
      }
      return json(200, "{}");
    }).build();
    assertTrue(flaky.request("GET", "/v1/usage", Map.of()).isJson());
    assertEquals(3, calls[0]);
  }

  @Test
  void retryLimitsAndClientErrors() {
    PiloterrClient limited = PiloterrClient.builder().apiKey("k").transport(transport).maxRetries(2).retryDelay(java.time.Duration.ofMillis(1)).build();
    transport.responder = request -> json(503, "{}");
    assertThrows(PiloterrApiException.class, () -> limited.request("GET", "/v1/usage", Map.of()));
    assertEquals(3, transport.requests.size());
    transport.responder = request -> json(402, "{}");
    assertThrows(PiloterrApiException.class, () -> limited.request("GET", "/v1/usage", Map.of()));
    assertEquals(4, transport.requests.size());
    transport.responder = request -> json(500, "{}");
    assertThrows(PiloterrApiException.class, () -> limited.request("GET", "/v1/usage", Map.of(), RequestOptions.builder().maxRetries(0).build()));
    assertEquals(5, transport.requests.size());
  }

  @Test
  void rateLimitsAreRetriedButNotQuotas() {
    Map<String, Integer> cases = new LinkedHashMap<>();
    cases.put("Rate limit exceeded: You've exceeded the rate limit on your subscription", 2);
    cases.put("Rate limit exceeded for the API key: quota daily", 1);
    cases.put("Invalid API Key", 1);
    for (Map.Entry<String, Integer> c : cases.entrySet()) {
      int[] calls = {0};
      PiloterrClient limited = PiloterrClient.builder().apiKey("k").retryDelay(java.time.Duration.ofMillis(1)).transport(request -> {
        calls[0]++;
        return calls[0] == 1 ? json(401, "{\"error\":\"" + c.getKey() + "\"}") : json(200, "{}");
      }).build();
      try {
        limited.request("GET", "/v1/usage", Map.of());
      } catch (PiloterrApiException e) {
        // expected for the non-retried cases
      }
      assertEquals(c.getValue(), calls[0], c.getKey());
    }
  }

  @Test
  void acceptsGlobalParameters() {
    client.amazonProduct(AmazonProductParams.builder().query("B09DFCB66S").fields("a,b.c").isAsync(true).softFail(false).build());
    String query = transport.requests.get(0).uri().getRawQuery();
    assertTrue(query.contains("fields=a%2Cb.c"), query);
    assertTrue(query.contains("is_async=true"), query);
    assertTrue(query.contains("soft_fail=false"), query);
  }

  @Test
  void batchKeepsOrderAndIsolatesFailures() {
    java.util.concurrent.atomic.AtomicInteger running = new java.util.concurrent.atomic.AtomicInteger();
    java.util.concurrent.atomic.AtomicInteger peak = new java.util.concurrent.atomic.AtomicInteger();
    List<BatchResult<Integer>> results = client.batch(List.of(1, 2, 3, 4, 5, 6), 2, n -> {
      peak.accumulateAndGet(running.incrementAndGet(), Math::max);
      try {
        Thread.sleep(5);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      running.decrementAndGet();
      if (n == 4) {
        throw new IllegalStateException("boom");
      }
      return n * 10;
    });
    assertEquals(2, peak.get());
    assertEquals(6, results.size());
    assertFalse(results.get(3).ok());
    assertEquals(60, results.get(5).value());
    assertEquals(3, results.get(3).index());
  }

  @Test
  void waitForJob() {
    List<String> statuses = new ArrayList<>(List.of("Queued", "Running", "CompletedJob"));
    transport.responder = request -> json(200, "{\"status\":\"" + statuses.remove(0) + "\",\"progress\":50}");
    List<JsonNode> seen = new ArrayList<>();
    ApiResponse job = client.waitForJob("abc", java.time.Duration.ofMillis(1), java.time.Duration.ofMinutes(1), seen::add);
    assertEquals("CompletedJob", job.json().get("status").asText());
    assertEquals(3, transport.requests.size());
    assertEquals("/v1/jobs/abc", transport.requests.get(0).uri().getPath());
    assertEquals(3, seen.size());
  }

  @Test
  void waitForJobTimesOut() {
    transport.responder = request -> json(200, "{\"status\":\"Running\"}");
    assertThrows(
        PiloterrJobTimeoutException.class,
        () -> client.waitForJob("abc", java.time.Duration.ofMillis(10), java.time.Duration.ofMillis(1), null));
  }
}
