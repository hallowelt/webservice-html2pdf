package com.hallowelt.mediawiki.services.html2pdf;

import java.awt.geom.Point2D;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.contentstream.PDFStreamEngine;
import org.apache.pdfbox.contentstream.operator.Operator;
import org.apache.pdfbox.contentstream.operator.OperatorProcessor;
import org.apache.pdfbox.contentstream.operator.state.Concatenate;
import org.apache.pdfbox.contentstream.operator.state.Restore;
import org.apache.pdfbox.contentstream.operator.state.Save;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSInteger;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSNumber;
import org.apache.pdfbox.cos.COSString;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.documentinterchange.logicalstructure.PDObjectReference;
import org.apache.pdfbox.pdmodel.documentinterchange.logicalstructure.PDStructureElement;
import org.apache.pdfbox.pdmodel.documentinterchange.logicalstructure.PDStructureNode;
import org.apache.pdfbox.pdmodel.documentinterchange.logicalstructure.PDStructureTreeRoot;
import org.apache.pdfbox.pdmodel.graphics.PDXObject;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.apache.pdfbox.pdmodel.interactive.action.PDActionURI;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotation;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink;
import org.apache.pdfbox.util.Matrix;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Makes the links of draw.io labels clickable.
 *
 * <p>{@link SvgForeignObjectBridge} draws a label into the form XObject of the SVG and writes the
 * link areas into the resources of that form. Where the form ends up on the page is only known
 * when the page is complete, so this class follows the page content, works out the page position
 * of every marked form and adds a link annotation there. In a tagged PDF the annotation also gets
 * a {@code Link} structure element.
 */
final class SvgLinkPostProcessor {

	private static final Logger logger = LoggerFactory.getLogger(SvgLinkPostProcessor.class);

	private SvgLinkPostProcessor() {
	}

	/**
	 * Adds the link annotations to {@code pdfFile} in place.
	 *
	 * @return the number of links that were added
	 */
	static int process(File pdfFile) throws IOException {
		int added;
		File output = File.createTempFile("links-", ".pdf", pdfFile.getParentFile());
		try {
			try (PDDocument document = Loader.loadPDF(pdfFile, IOUtils.createTempFileOnlyStreamCache())) {
				added = process(document);
				if (added > 0) {
					document.save(output);
				}
			}
			if (added > 0) {
				Files.move(output.toPath(), pdfFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
			}
		} finally {
			Files.deleteIfExists(output.toPath());
		}
		return added;
	}

	static int process(PDDocument document) throws IOException {
		COSName key = COSName.getPDFName(SvgForeignObjectBridge.LINKS_KEY);
		List<COSDictionary> markedResources = new ArrayList<>();
		int added = 0;
		for (PDPage page : document.getPages()) {
			Finder finder = new Finder(key, markedResources);
			finder.processPage(page);
			PDRectangle pageArea = page.getCropBox();
			for (Found found : finder.found) {
				// A diagram that continues on the next page is drawn there again, shifted. Only the part
				// of a link that lies on the page is kept, and a mere sliver at the edge is dropped.
				PDRectangle visible = intersection(pageArea, found.rectangle);
				if (visible == null || visible.getWidth() < MIN_SIZE || visible.getHeight() < MIN_SIZE) {
					continue;
				}
				PDAnnotationLink link = new PDAnnotationLink();
				link.setRectangle(visible);
				link.setBorder(new COSArray(java.util.List.of(COSInteger.ZERO, COSInteger.ZERO, COSInteger.ZERO)));
				link.setPrinted(true);
				link.setContents(found.uri);
				PDActionURI action = new PDActionURI();
				action.setURI(found.uri);
				link.setAction(action);

				List<PDAnnotation> annotations = new ArrayList<>(page.getAnnotations());
				annotations.add(link);
				page.setAnnotations(annotations);
				try {
					tag(document, page, link, found.uri);
				} catch (RuntimeException e) {
					logger.warn("Could not tag a link annotation for PDF/UA: " + e);
				}
				added++;
			}
		}
		// the marker has done its job
		for (COSDictionary resources : markedResources) {
			resources.removeItem(key);
		}
		if (added > 0) {
			logger.info("Added " + added + " link annotation(s) for links in SVG labels");
		}
		return added;
	}

	/** Smallest width and height, in points, that a link area must keep on the page. */
	private static final float MIN_SIZE = 3f;

	private static PDRectangle intersection(PDRectangle a, PDRectangle b) {
		float left = Math.max(a.getLowerLeftX(), b.getLowerLeftX());
		float bottom = Math.max(a.getLowerLeftY(), b.getLowerLeftY());
		float right = Math.min(a.getUpperRightX(), b.getUpperRightX());
		float top = Math.min(a.getUpperRightY(), b.getUpperRightY());
		if (right <= left || top <= bottom) {
			return null;
		}
		return new PDRectangle(left, bottom, right - left, top - bottom);
	}

	/** One link area on a page. */
	private static final class Found {
		final PDRectangle rectangle;
		final String uri;

		Found(PDRectangle rectangle, String uri) {
			this.rectangle = rectangle;
			this.uri = uri;
		}
	}

	/** Follows the page content and calculates the position of every form with link areas. */
	private static final class Finder extends PDFStreamEngine {

		final List<Found> found = new ArrayList<>();
		private final COSName key;
		private final List<COSDictionary> markedResources;

		Finder(COSName key, List<COSDictionary> markedResources) {
			this.key = key;
			this.markedResources = markedResources;
			addOperator(new Concatenate(this));
			addOperator(new Save(this));
			addOperator(new Restore(this));
			addOperator(new OperatorProcessor(this) {
				@Override
				public void process(Operator operator, List<COSBase> operands) throws IOException {
					if (operands.isEmpty() || !(operands.get(0) instanceof COSName name)) {
						return;
					}
					PDXObject xobject = getContext().getResources().getXObject(name);
					if (xobject instanceof PDFormXObject form) {
						visit(form);
					}
				}

				@Override
				public String getName() {
					return "Do";
				}
			});
		}

		private void visit(PDFormXObject form) throws IOException {
			COSDictionary resources = form.getResources() != null ? form.getResources().getCOSObject() : null;
			COSArray list = resources != null ? resources.getCOSArray(key) : null;
			if (list == null) {
				// some other form, there may be one of ours inside
				showForm(form);
				return;
			}
			if (!markedResources.contains(resources)) {
				markedResources.add(resources);
			}
			Matrix toPage = form.getMatrix().multiply(getGraphicsState().getCurrentTransformationMatrix());
			float height = form.getBBox() != null ? form.getBBox().getUpperRightY() : 0;
			for (int i = 0; i + 4 < list.size(); i += 5) {
				float x0 = ((COSNumber) list.getObject(i)).floatValue();
				float y0 = height - ((COSNumber) list.getObject(i + 1)).floatValue();
				float x1 = ((COSNumber) list.getObject(i + 2)).floatValue();
				float y1 = height - ((COSNumber) list.getObject(i + 3)).floatValue();
				String uri = ((COSString) list.getObject(i + 4)).getString();

				Point2D.Float a = toPage.transformPoint(x0, y0);
				Point2D.Float b = toPage.transformPoint(x1, y1);
				PDRectangle rectangle = new PDRectangle(Math.min(a.x, b.x), Math.min(a.y, b.y),
					Math.abs(b.x - a.x), Math.abs(b.y - a.y));
				found.add(new Found(rectangle, uri));
			}
		}
	}

	/** Tags the annotation as a Link, if the document is tagged. */
	private static void tag(PDDocument document, PDPage page, PDAnnotationLink link, String uri) {
		PDStructureTreeRoot root = document.getDocumentCatalog().getStructureTreeRoot();
		if (root == null) {
			return;
		}
		PDStructureNode parent = root;
		for (Object kid : root.getKids()) {
			if (kid instanceof PDStructureElement element) {
				parent = element;
				break;
			}
		}
		PDStructureElement element = new PDStructureElement("Link", parent);
		element.setPage(page);
		element.setAlternateDescription(uri);
		PDObjectReference reference = new PDObjectReference();
		reference.setReferencedObject(link);
		element.appendKid(reference);
		parent.appendKid(element);

		int key = root.getParentTreeNextKey();
		if (key < 0) {
			key = 0;
		}
		link.setStructParent(key);
		root.setParentTreeNextKey(key + 1);
		appendToParentTree(root, key, element.getCOSObject());
	}

	/** Appends an entry at the end of the number tree, which is where the new highest key belongs. */
	private static void appendToParentTree(PDStructureTreeRoot root, int key, COSDictionary value) {
		COSBase tree = root.getCOSObject().getDictionaryObject(COSName.PARENT_TREE);
		if (!(tree instanceof COSDictionary node)) {
			throw new IllegalStateException("no parent tree");
		}
		List<COSDictionary> path = new ArrayList<>();
		path.add(node);
		while (node.getCOSArray(COSName.NUMS) == null) {
			COSArray kids = node.getCOSArray(COSName.KIDS);
			if (kids == null || kids.size() == 0 || !(kids.getObject(kids.size() - 1) instanceof COSDictionary last)) {
				throw new IllegalStateException("parent tree without entries");
			}
			node = last;
			path.add(node);
		}
		COSArray nums = node.getCOSArray(COSName.NUMS);
		nums.add(COSInteger.get(key));
		nums.add(value);
		// widen the limits on the way down
		for (COSDictionary step : path) {
			COSArray limits = step.getCOSArray(COSName.LIMITS);
			if (limits != null && limits.size() == 2) {
				limits.set(1, COSInteger.get(key));
			}
		}
	}
}
