package com.hallowelt.mediawiki.services.html2pdf;

import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.xml.transform.OutputKeys;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;

import org.apache.batik.bridge.AbstractGraphicsNodeBridge;
import org.apache.batik.bridge.Bridge;
import org.apache.batik.bridge.BridgeContext;
import org.apache.batik.bridge.UnitProcessor;
import org.apache.batik.gvt.CompositeGraphicsNode;
import org.apache.batik.gvt.GraphicsNode;
import org.apache.batik.gvt.ShapeNode;
import org.apache.batik.util.SVGConstants;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSFloat;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSString;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openhtmltopdf.java2d.api.FSPage;
import com.openhtmltopdf.java2d.api.FSPageProcessor;
import com.openhtmltopdf.java2d.api.Java2DRendererBuilder;
import com.openhtmltopdf.extend.FSSupplier;
import com.openhtmltopdf.outputdevice.helper.BaseRendererBuilder;
import com.openhtmltopdf.outputdevice.helper.BaseRendererBuilder.PageSizeUnits;

import de.rototor.pdfbox.graphics2d.PdfBoxGraphics2D;
import de.rototor.pdfbox.graphics2d.PdfBoxGraphics2DFontTextDrawer;

/**
 * Bridge for the SVG {@code foreignObject} element.
 *
 * <p>Batik skips this element. draw.io stores every HTML label in one and adds a
 * plain text copy as an alternative, which is what ended up in the PDF. This
 * bridge lays out the XHTML inside the element with the HTML renderer that is
 * already part of the service and paints the result into the SVG graphics.
 *
 * <p>draw.io positions a label with a flex box that is centred around a point
 * ({@code padding-top} is that point). The renderer has no flexbox, so that
 * placement is worked out here from the inline style of the outer element.
 *
 * <p>The text is written into the PDF as text with the fonts embedded, so it can be selected and
 * searched. Links in a label and links around a whole shape are noted in the resources of the
 * SVG form; {@link SvgLinkPostProcessor} turns them into link annotations once the page position
 * of the diagram is known.
 *
 * <p>Registering this bridge only makes sense together with the standard
 * feature strings in the user agent. Otherwise a {@code switch} never selects
 * the element and the alternative text is drawn instead.
 */
public class SvgForeignObjectBridge extends AbstractGraphicsNodeBridge {

	private static final Logger logger = LoggerFactory.getLogger(SvgForeignObjectBridge.class);

	/** Registers the fonts used for labels on the renderer that lays them out. */
	public static volatile Consumer<Java2DRendererBuilder> fontSetup = b -> b.useEnvironmentFonts(true);

	/** Fonts as the label renderer knows them: file name inside the font, mapped to the font data. */
	private static final List<FSSupplier<InputStream>> FONT_SOURCES =
		new CopyOnWriteArrayList<>();
	private static final Map<String, FSSupplier<InputStream>> FONT_BY_NAME =
		new ConcurrentHashMap<>();
	private static final Set<String> REGISTERED = ConcurrentHashMap.newKeySet();
	private static final Set<String> UNKNOWN_FONTS = ConcurrentHashMap.newKeySet();

	/**
	 * Registers a font for the label renderer and remembers it, so that the text can later be
	 * written into the PDF with the very same font.
	 */
	public static void useFont(Java2DRendererBuilder builder, FSSupplier<InputStream> source,
			String family, int weight, BaseRendererBuilder.FontStyle style) {
		builder.useFont(source, family, weight, style, true);
		if (REGISTERED.add(family + "|" + weight + "|" + style)) {
			FONT_SOURCES.add(source);
		}
	}

	private static FSSupplier<InputStream> findFont(String awtName) {
		FSSupplier<InputStream> known = FONT_BY_NAME.get(awtName);
		if (known != null || UNKNOWN_FONTS.contains(awtName)) {
			return known;
		}
		for (FSSupplier<InputStream> source : FONT_SOURCES) {
			try (InputStream in = source.supply()) {
				String name = Font.createFont(Font.TRUETYPE_FONT, in).getFontName();
				FONT_BY_NAME.putIfAbsent(name, source);
			} catch (Exception ex) {
				logger.debug("Skipping a font file that cannot be read as a font", ex);
			}
		}
		known = FONT_BY_NAME.get(awtName);
		if (known == null) {
			UNKNOWN_FONTS.add(awtName);
		}
		return known;
	}

	/** The PDF fonts that were already embedded, per document. */
	private static final Map<PDDocument, Map<String, PDFont>> PDF_FONTS =
		Collections.synchronizedMap(new WeakHashMap<>());

	private static PDFont embeddedFont(Font font, PDDocument document) throws IOException {
		String name = font.getFontName();
		Map<String, PDFont> perDocument =
			PDF_FONTS.computeIfAbsent(document, d -> new ConcurrentHashMap<>());
		PDFont loaded = perDocument.get(name);
		if (loaded != null) {
			return loaded;
		}
		FSSupplier<InputStream> source = findFont(name);
		if (source == null) {
			return null;
		}
		try (InputStream in = source.supply()) {
			loaded = PDType0Font.load(document, in, true);
		}
		perDocument.put(name, loaded);
		return loaded;
	}

	/**
	 * Name of the private entry in the resources of the SVG form in the PDF. It lists the link
	 * areas (x0, y0, x1, y1, URI) of the diagram; {@link SvgLinkPostProcessor} turns them into
	 * link annotations, because the page position of the diagram is only known there.
	 */
	public static final String LINKS_KEY = "HWLinks";

	private static final ThreadLocal<Boolean> LINKS_RECORDED = ThreadLocal.withInitial(() -> Boolean.FALSE);

	/** Returns whether the current thread recorded links since the last call, and resets that. */
	public static boolean takeLinksRecorded() {
		boolean recorded = LINKS_RECORDED.get();
		LINKS_RECORDED.set(Boolean.FALSE);
		return recorded;
	}

	private static boolean isUsableLink(String href) {
		String lower = href.toLowerCase(Locale.ROOT);
		return lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("mailto:");
	}

	@Override
	public String getLocalName() {
		return SVGConstants.SVG_FOREIGN_OBJECT_TAG;
	}

	@Override
	public Bridge getInstance() {
		return new SvgForeignObjectBridge();
	}

	@Override
	protected GraphicsNode instantiateGraphicsNode() {
		return new HtmlNode();
	}

	@Override
	public boolean isComposite() {
		// the children belong to another namespace and are drawn by the node itself
		return false;
	}

	@Override
	public void buildGraphicsNode(BridgeContext ctx, Element e, GraphicsNode node) {
		UnitProcessor.Context uctx = UnitProcessor.createContext(ctx, e);
		float x = coordinate(e, SVGConstants.SVG_X_ATTRIBUTE, uctx, true);
		float y = coordinate(e, SVGConstants.SVG_Y_ATTRIBUTE, uctx, false);
		float w = length(e, SVGConstants.SVG_WIDTH_ATTRIBUTE, uctx, true);
		float h = length(e, SVGConstants.SVG_HEIGHT_ATTRIBUTE, uctx, false);

		HtmlNode htmlNode = (HtmlNode) node;
		htmlNode.setShape(new Rectangle2D.Float(x, y, w, h));
		htmlNode.content = firstElementChild(e);
		// a link around the whole shape: remember its target and the node that covers it
		int depth = 0;
		for (Node parent = e.getParentNode(); parent instanceof Element parentElement; parent = parent.getParentNode()) {
			depth++;
			if ("a".equals(parentElement.getLocalName())) {
				String href = parentElement.getAttributeNS("http://www.w3.org/1999/xlink", "href");
				if (href.isEmpty()) {
					href = parentElement.getAttributeNS(null, "href");
				}
				if (isUsableLink(href)) {
					htmlNode.anchorHref = href;
					// the nodes of the surrounding elements are not linked yet, so only the number of
					// levels up to the anchor is kept
					htmlNode.anchorLevels = depth;
				}
				break;
			}
		}
		super.buildGraphicsNode(ctx, e, node);
	}

	private static float coordinate(Element e, String attr, UnitProcessor.Context uctx, boolean horizontal) {
		String value = e.getAttributeNS(null, attr);
		if (value.isEmpty()) {
			return 0;
		}
		return horizontal
			? UnitProcessor.svgHorizontalCoordinateToUserSpace(value, attr, uctx)
			: UnitProcessor.svgVerticalCoordinateToUserSpace(value, attr, uctx);
	}

	private static float length(Element e, String attr, UnitProcessor.Context uctx, boolean horizontal) {
		String value = e.getAttributeNS(null, attr);
		if (value.isEmpty()) {
			return 0;
		}
		return horizontal
			? UnitProcessor.svgHorizontalLengthToUserSpace(value, attr, uctx)
			: UnitProcessor.svgVerticalLengthToUserSpace(value, attr, uctx);
	}

	private static Element firstElementChild(Element e) {
		for (Node child = e.getFirstChild(); child != null; child = child.getNextSibling()) {
			if (child.getNodeType() == Node.ELEMENT_NODE) {
				return (Element) child;
			}
		}
		return null;
	}

	private static final Pattern LIGHT_DARK = Pattern.compile(
		"light-dark\\(\\s*(rgba?\\([^)]*\\)|#[0-9a-fA-F]+|[a-zA-Z]+)\\s*,(?:[^()]|\\([^()]*\\))*\\)");
	private static final Pattern FONT_FAMILY = Pattern.compile("(font-family\\s*:\\s*)([^;\"]+)", Pattern.CASE_INSENSITIVE);

	/**
	 * Takes the light variant of light-dark() colours and maps the font families to
	 * the ones the service provides. The default family is always added as last
	 * entry, so an unknown family cannot lead to a missing font.
	 */
	private static String prepareStyles(String body) {
		String result = LIGHT_DARK.matcher(body).replaceAll("$1");
		return FONT_FAMILY.matcher(result).replaceAll(m -> Matcher.quoteReplacement(
			m.group(1) + mapFamilies(m.group(2)) + ", Helvetica"));
	}

	private static String mapFamilies(String families) {
		LinkedHashSet<String> mapped = new LinkedHashSet<>();
		for (String family : families.split(",")) {
			String name = family.trim().replace("'", "").replace("\"", "").replace("&quot;", "");
			switch (name.toLowerCase(Locale.ROOT)) {
				case "arial", "helvetica", "helvetica neue", "verdana", "tahoma", "calibri", "segoe ui", "sans-serif" ->
					mapped.add("Helvetica");
				case "times new roman", "times", "georgia", "cambria", "serif" -> mapped.add("Times");
				case "courier new", "courier", "consolas", "lucida console", "monospace" -> mapped.add("Courier");
				default -> {
					if (!name.isEmpty()) {
						mapped.add(family.trim());
					}
				}
			}
		}
		return String.join(", ", mapped);
	}

	/**
	 * The label is laid out at a larger size, so that the rounding of glyph widths hardly matters,
	 * and scaled back when it is drawn.
	 */
	private static final int SCALE = 4;
	private static final Pattern PX_VALUE = Pattern.compile("(-?[0-9]*\\.?[0-9]+)px");
	private static final Pattern SIZE_ATTRIBUTE = Pattern.compile("\\b(width|height)=\"([0-9]+(?:\\.[0-9]+)?)\"");

	private static String scaleSizes(String markup) {
		String result = PX_VALUE.matcher(markup).replaceAll(m -> Matcher.quoteReplacement(
			(Double.parseDouble(m.group(1)) * SCALE) + "px"));
		return SIZE_ATTRIBUTE.matcher(result).replaceAll(m -> Matcher.quoteReplacement(
			m.group(1) + "=\"" + Math.round(Double.parseDouble(m.group(2)) * SCALE) + "\""));
	}

	private static String serialize(Node node) throws Exception {
		Transformer transformer = TransformerFactory.newInstance().newTransformer();
		transformer.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes");
		StringWriter out = new StringWriter();
		transformer.transform(new DOMSource(node), new StreamResult(out));
		return out.toString();
	}

	private static String cssValue(String style, String property) {
		Matcher m = Pattern
			.compile("(?:^|;)\\s*" + Pattern.quote(property) + "\\s*:\\s*([^;]+)", Pattern.CASE_INSENSITIVE)
			.matcher(style);
		return m.find() ? m.group(1).trim() : "";
	}

	private static double cssPixels(String style, String property, double fallback) {
		Matcher m = Pattern.compile("(-?[0-9.]+)px").matcher(cssValue(style, property));
		return m.find() ? Double.parseDouble(m.group(1)) : fallback;
	}

	/** Graphics node that paints the HTML content of the element. */
	static class HtmlNode extends ShapeNode {

		Element content;

		@Override
		public void primitivePaint(Graphics2D g2d) {
			if (content == null) {
				return;
			}
			try {
				paintContent(g2d);
			} catch (Exception ex) {
				// A label that cannot be drawn must not break the whole image.
				logger.warn("Could not draw an HTML label of an SVG image", ex);
			}
		}

		private void paintContent(Graphics2D g2d) throws Exception {
			Rectangle2D area = getShape().getBounds2D();
			String style = content.getAttribute("style");
			boolean drawio = cssValue(style, "display").equals("flex");

			double left = 0;
			double width = area.getWidth();
			double pointY = 0;
			String vertical = "";
			if (drawio) {
				left = cssPixels(style, "margin-left", 0);
				width = cssPixels(style, "width", width);
				pointY = cssPixels(style, "padding-top", 0);
				vertical = cssValue(style, "align-items");
			}

			String body = bodyOf(content, drawio);

			// Like the browser: text that cannot be broken any further and is wider than the
			// label is centred (or aligned to the end), not cut off at the right side.
			double shiftX = 0;
			if (drawio) {
				try {
					double needed = widestWord(body, width);
					if (needed > width) {
						String justify = cssValue(style, "justify-content");
						double extra = needed - width;
						shiftX = justify.contains("start") ? 0 : justify.contains("end") ? extra : extra / 2;
						width = needed;
					}
				} catch (Exception ex) {
					logger.debug("Could not measure the widest word of a label, keeping the plain layout", ex);
				}
			}

			String html = page(body, left, width, "");

			// extra room to the right so that overflowing text is not cut off
			int pageWidth = (int) Math.ceil((left + width) * SCALE) + 200 * SCALE;
			double height = measureHeight(html, pageWidth) / (double) SCALE;

			double offsetX = area.getX() - shiftX;
			double offsetY = area.getY();
			if (drawio) {
				if (vertical.contains("start")) {
					offsetY += pointY;
				} else if (vertical.contains("end")) {
					offsetY += pointY + 1 - height;
				} else {
					offsetY += pointY + 0.5 - height / 2.0;
				}
			}

			Graphics2D g = (Graphics2D) g2d.create();
			try {
				if (g instanceof PdfBoxGraphics2D) {
					// Write the text as text, with the font embedded in the PDF, so that it can
					// be selected and searched. Anything that cannot be written that way (a
					// character the font does not have) is still drawn as outline.
					((PdfBoxGraphics2D) g).setFontTextDrawer(new PdfBoxGraphics2DFontTextDrawer() {
						@Override
						protected PDFont mapFont(Font font, IFontTextDrawerEnv env) {
							try {
								return embeddedFont(font, env.getDocument());
							} catch (Exception ex) {
								logger.debug("Could not embed font {}", font.getFontName(), ex);
								return null;
							}
						}
					});
				}
				g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS,
					RenderingHints.VALUE_FRACTIONALMETRICS_ON);
				g.translate(offsetX, offsetY);
				g.scale(1.0 / SCALE, 1.0 / SCALE);
				render(html, pageWidth, g);

				if (g instanceof PdfBoxGraphics2D) {
					recordLinks((PdfBoxGraphics2D) g, g2d.getTransform(), drawio, left, width, pageWidth);
				}
			} finally {
				g.dispose();
			}
		}

		/** The label markup with sizes and styles prepared for the renderer. */
		private static String bodyOf(Element content, boolean drawio) throws Exception {
			String body;
			if (drawio) {
				StringBuilder inner = new StringBuilder();
				for (Node child = content.getFirstChild(); child != null; child = child.getNextSibling()) {
					inner.append(serialize(child));
				}
				body = inner.toString();
			} else {
				body = serialize(content);
			}
			return scaleSizes(prepareStyles(body));
		}

		private static String page(String body, double left, double width, String extraCss) {
			return "<html xmlns=\"http://www.w3.org/1999/xhtml\"><head><style>"
				+ "@page { margin: 0; }"
				+ "html, body { margin: 0; padding: 0; background: transparent; font-family: Helvetica; }"
				+ extraCss
				+ "</style></head><body><div style=\"margin-left:" + (left * SCALE) + "px; width:" + (width * SCALE) + "px;\">"
				+ body + "</div></body></html>";
		}

		/** Target of a link around the whole shape and the node that covers it, if there is one. */
		String anchorHref;
		int anchorLevels;

		/**
		 * Notes where the links of this label are, so that they can be made clickable in the PDF.
		 * The areas are stored in the coordinates of the form that holds the diagram.
		 */
		private void recordLinks(PdfBoxGraphics2D g, AffineTransform nodeToForm, boolean drawio, double left,
				double width, int pageWidth) {
			try {
				AffineTransform labelToForm = g.getTransform();
				boolean hasAnchor = anchorHref != null && anchorLevels > 0;
				if (hrefsOfLabel().isEmpty() && !hasAnchor) {
					return;
				}
				Measured measured = measureLinks(drawio, left, width, pageWidth);
				for (LinkArea area : measured.links) {
					addLink(g, labelToForm.createTransformedShape(area.rect).getBounds2D(), area.href);
				}
				if (hasAnchor) {
					// the area of the other shapes inside the anchor, together with the text of the label
					GraphicsNode anchor = this;
					for (int i = 0; i < anchorLevels && anchor != null; i++) {
						anchor = anchor.getParent();
					}
					Rectangle2D area = null;
					if (anchor instanceof CompositeGraphicsNode) {
						AffineTransform anchorToForm = new AffineTransform(nodeToForm);
						anchorToForm.concatenate(getGlobalTransform().createInverse());
						anchorToForm.concatenate(anchor.getGlobalTransform());
						Rectangle2D shapes = boundsWithoutLabels(anchor);
						if (shapes != null) {
							area = anchorToForm.createTransformedShape(shapes).getBounds2D();
						}
					}
					if (measured.ink != null) {
						Rectangle2D ink = labelToForm.createTransformedShape(measured.ink).getBounds2D();
						if (area == null) {
							area = ink;
						} else {
							area.add(ink);
						}
					}
					if (area != null && !area.isEmpty()) {
						addLink(g, area, anchorHref);
					}
				}
			} catch (Exception ex) {
				// the label stays visible, only its links are lost
				logger.warn("Could not determine the links of an HTML label", ex);
			}
		}

		/** Bounds of everything inside a node except the HTML labels (whose box is the whole image). */
		private static Rectangle2D boundsWithoutLabels(GraphicsNode node) {
			if (node instanceof HtmlNode) {
				return null;
			}
			if (!(node instanceof CompositeGraphicsNode composite)) {
				return node.getPrimitiveBounds();
			}
			Rectangle2D union = null;
			for (Object child : composite.getChildren()) {
				GraphicsNode childNode = (GraphicsNode) child;
				Rectangle2D bounds = boundsWithoutLabels(childNode);
				if (bounds == null) {
					continue;
				}
				AffineTransform transform = childNode.getTransform();
				if (transform != null) {
					bounds = transform.createTransformedShape(bounds).getBounds2D();
				}
				if (union == null) {
					union = new Rectangle2D.Double();
					union.setRect(bounds);
				} else {
					union.add(bounds);
				}
			}
			return union;
		}

		private static void addLink(PdfBoxGraphics2D g, Rectangle2D rect, String href) {
			COSArray list = g.getResources().getCOSObject().getCOSArray(COSName.getPDFName(LINKS_KEY));
			if (list == null) {
				list = new COSArray();
				g.getResources().getCOSObject().setItem(COSName.getPDFName(LINKS_KEY), list);
			}
			float[] values = { (float) rect.getMinX(), (float) rect.getMinY(), (float) rect.getMaxX(), (float) rect.getMaxY() };
			for (int i = 0; i + 4 < list.size(); i += 5) {
				// the same area and target twice (several labels inside one anchor): once is enough
				if (list.getString(i + 4).equals(href) && Math.abs(((COSFloat) list.get(i)).floatValue() - values[0]) < 0.01f
						&& Math.abs(((COSFloat) list.get(i + 1)).floatValue() - values[1]) < 0.01f
						&& Math.abs(((COSFloat) list.get(i + 2)).floatValue() - values[2]) < 0.01f
						&& Math.abs(((COSFloat) list.get(i + 3)).floatValue() - values[3]) < 0.01f) {
					return;
				}
			}
			for (float value : values) {
				list.add(new COSFloat(value));
			}
			list.add(new COSString(href));
			LINKS_RECORDED.set(Boolean.TRUE);
		}

		private List<String> hrefsOfLabel() {
			List<String> hrefs = new ArrayList<>();
			collectHrefs(content, hrefs);
			return hrefs;
		}

		private static void collectHrefs(Node node, List<String> hrefs) {
			if (node instanceof Element element && "a".equalsIgnoreCase(localName(element))) {
				String href = element.getAttribute("href");
				if (isUsableLink(href) && !hrefs.contains(href) && hrefs.size() < MAX_LINKS) {
					hrefs.add(href);
				}
			}
			for (Node child = node.getFirstChild(); child != null; child = child.getNextSibling()) {
				collectHrefs(child, hrefs);
			}
		}

		private static String localName(Node node) {
			return node.getLocalName() != null ? node.getLocalName() : node.getNodeName();
		}

		/** Gives every usable link its own class, on a copy of the label. */
		private static void markLinks(Node node, List<String> hrefs) {
			if (node instanceof Element element && "a".equalsIgnoreCase(localName(element))) {
				int index = hrefs.indexOf(element.getAttribute("href"));
				if (index >= 0) {
					String existing = element.getAttribute("class");
					element.setAttribute("class", (existing.isEmpty() ? "" : existing + " ") + "hwlink" + index);
				}
			}
			for (Node child = node.getFirstChild(); child != null; child = child.getNextSibling()) {
				markLinks(child, hrefs);
			}
		}

		private static final int MAX_LINKS = 12;

		private static final class LinkArea {
			final Rectangle2D rect;
			final String href;

			LinkArea(Rectangle2D rect, String href) {
				this.rect = rect;
				this.href = href;
			}
		}

		private static final class Measured {
			final List<LinkArea> links = new ArrayList<>();
			/** Area covered by all of the label, or null if nothing is drawn. */
			Rectangle2D ink;
		}

		/**
		 * Finds where the links are by drawing the label a second time, with every link in a colour
		 * of its own and everything else white. A link that runs over several lines gets one area
		 * per line. The areas are in the scaled pixels of the label layout.
		 */
		private Measured measureLinks(boolean drawio, double left, double width, int pageWidth) throws Exception {
			List<String> hrefs = hrefsOfLabel();
			Element copy = (Element) content.cloneNode(true);
			markLinks(copy, hrefs);

			StringBuilder css = new StringBuilder();
			css.append("* { color: #ffffff !important; background: none !important; border-color: #ffffff !important; }");
			css.append("img { visibility: hidden !important; }");
			for (int i = 0; i < hrefs.size(); i++) {
				css.append("a.hwlink").append(i).append(", a.hwlink").append(i)
					.append(" * { color: rgb(0,0,").append(20 * (i + 1)).append(") !important; }");
			}
			String html = page(bodyOf(copy, drawio), left, width, css.toString());

			Measured result = new Measured();
			int height = measureHeight(html, pageWidth);
			if (height < 1 || height > 6000) {
				return result;
			}
			BufferedImage image = new BufferedImage(pageWidth, height, BufferedImage.TYPE_INT_ARGB);
			Graphics2D target = image.createGraphics();
			try {
				target.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS,
					RenderingHints.VALUE_FRACTIONALMETRICS_ON);
				render(html, pageWidth, target);
			} finally {
				target.dispose();
			}

			int[] row = new int[pageWidth];
			// per link: the bands of rows that have pixels of it (first row, last row, left, right)
			List<List<int[]>> bands = new ArrayList<>();
			for (int i = 0; i < hrefs.size(); i++) {
				bands.add(new ArrayList<>());
			}
			int[] open = new int[hrefs.size() * 4];
			boolean[] isOpen = new boolean[hrefs.size()];
			int inkTop = Integer.MAX_VALUE, inkBottom = -1, inkLeft = Integer.MAX_VALUE, inkRight = -1;
			for (int y = 0; y <= height; y++) {
				int[] minX = new int[hrefs.size()];
				int[] maxX = new int[hrefs.size()];
				Arrays.fill(minX, Integer.MAX_VALUE);
				Arrays.fill(maxX, -1);
				if (y < height) {
					image.getRGB(0, y, pageWidth, 1, row, 0, pageWidth);
					for (int x = 0; x < pageWidth; x++) {
						int argb = row[x];
						if ((argb >>> 24) < 64) {
							continue;
						}
						inkTop = Math.min(inkTop, y);
						inkBottom = Math.max(inkBottom, y);
						inkLeft = Math.min(inkLeft, x);
						inkRight = Math.max(inkRight, x);
						int blue = argb & 0xff;
						if (hrefs.isEmpty() || ((argb >> 16) & 0xff) > 40 || ((argb >> 8) & 0xff) > 40 || blue < 10) {
							continue;
						}
						int index = Math.min(hrefs.size() - 1, Math.max(0, Math.round(blue / 20f) - 1));
						minX[index] = Math.min(minX[index], x);
						maxX[index] = Math.max(maxX[index], x);
					}
				}
				for (int i = 0; i < hrefs.size(); i++) {
					if (maxX[i] >= 0) {
						if (!isOpen[i]) {
							isOpen[i] = true;
							open[i * 4] = y;
							open[i * 4 + 2] = minX[i];
							open[i * 4 + 3] = maxX[i];
						} else {
							open[i * 4 + 2] = Math.min(open[i * 4 + 2], minX[i]);
							open[i * 4 + 3] = Math.max(open[i * 4 + 3], maxX[i]);
						}
						open[i * 4 + 1] = y;
					} else if (isOpen[i]) {
						bands.get(i).add(new int[] { open[i * 4], open[i * 4 + 1], open[i * 4 + 2], open[i * 4 + 3] });
						isOpen[i] = false;
					}
				}
			}

			for (int i = 0; i < hrefs.size(); i++) {
				List<int[]> merged = new ArrayList<>();
				for (int[] band : bands.get(i)) {
					int[] previous = merged.isEmpty() ? null : merged.get(merged.size() - 1);
					// Thin bands are underlines and the dots of i and j: they belong to the letters next to them
					boolean thin = band[1] - band[0] < 3 * SCALE;
					boolean previousThin = previous != null && previous[1] - previous[0] < 3 * SCALE;
					if (previous != null && (thin || previousThin) && band[0] - previous[1] <= 4 * SCALE) {
						previous[1] = band[1];
						previous[2] = Math.min(previous[2], band[2]);
						previous[3] = Math.max(previous[3], band[3]);
					} else {
						merged.add(band);
					}
				}
				double pad = SCALE;
				for (int[] band : merged) {
					result.links.add(new LinkArea(new Rectangle2D.Double(band[2] - pad, band[0] - pad,
						band[3] - band[2] + 1 + 2 * pad, band[1] - band[0] + 1 + 2 * pad), hrefs.get(i)));
				}
			}
			if (inkRight >= 0) {
				result.ink = new Rectangle2D.Double(inkLeft, inkTop, inkRight - inkLeft + 1, inkBottom - inkTop + 1);
			}
			return result;
		}

		/** Width of the widest part that cannot be broken, in label pixels. */
		private static double widestWord(String body, double width) throws Exception {
			int pageWidth = (int) Math.ceil(width + 400) * SCALE;
			// a width of one pixel makes the label as narrow as it can get
			String html = page(body, 0, 1.0, "");
			int height = measureHeight(html, pageWidth);
			if (height < 1 || height > 6000) {
				return 0;
			}
			BufferedImage image = new BufferedImage(pageWidth, height, BufferedImage.TYPE_INT_ARGB);
			Graphics2D target = image.createGraphics();
			try {
				target.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS,
					RenderingHints.VALUE_FRACTIONALMETRICS_ON);
				render(html, pageWidth, target);
			} finally {
				target.dispose();
			}
			int right = -1;
			int[] row = new int[pageWidth];
			for (int y = 0; y < height; y++) {
				image.getRGB(0, y, pageWidth, 1, row, 0, pageWidth);
				for (int x = pageWidth - 1; x > right; x--) {
					if ((row[x] >>> 24) != 0) {
						right = x;
						break;
					}
				}
			}
			return (right + 1) / (double) SCALE;
		}

		private static Java2DRendererBuilder newBuilder(String html, int pageWidth) {
			Java2DRendererBuilder builder = new Java2DRendererBuilder();
			fontSetup.accept(builder);
			// the layout graphics only measure text
			BufferedImage measuring = new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB);
			Graphics2D layoutGraphics = measuring.createGraphics();
			layoutGraphics.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS,
				RenderingHints.VALUE_FRACTIONALMETRICS_ON);
			layoutGraphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,
				RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
			builder.useLayoutGraphics(layoutGraphics);
			builder.withHtmlContent(html, null);
			// one CSS pixel is one unit, the page size is given in inches of 72 units
			builder.useDefaultPageSize(pageWidth / 72f, 10f, PageSizeUnits.INCHES);
			return builder;
		}

		private static int measureHeight(String html, int pageWidth) throws Exception {
			int[] height = new int[1];
			Java2DRendererBuilder builder = newBuilder(html, pageWidth);
			builder.toSinglePage(new FSPageProcessor() {
				@Override
				public FSPage createPage(int pageNumber, int width, int pageHeight) {
					height[0] = pageHeight;
					Graphics2D scratch = new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB).createGraphics();
					return () -> scratch;
				}

				@Override
				public void finishPage(FSPage page) {
				}
			});
			builder.runFirstPage();
			return height[0];
		}

		private static void render(String html, int pageWidth, Graphics2D target) throws Exception {
			Java2DRendererBuilder builder = newBuilder(html, pageWidth);
			builder.toSinglePage(new FSPageProcessor() {
				@Override
				public FSPage createPage(int pageNumber, int width, int height) {
					return () -> target;
				}

				@Override
				public void finishPage(FSPage page) {
				}
			});
			builder.runFirstPage();
		}
	}
}
