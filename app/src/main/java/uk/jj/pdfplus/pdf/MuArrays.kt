package uk.jj.pdfplus.pdf

import com.artifex.mupdf.fitz.PDFObject

/**
 * Adds [item] to the end of this PDF array.
 *
 * Use this instead of PDFObject.push(PDFObject): the library's push releases the caller's
 * reference to the item as well as keeping its own, so once the Java wrapper is collected the
 * array is left pointing at a freed object and the page or form is damaged. Putting at the end
 * keeps exactly one new reference for the array.
 */
fun PDFObject.append(item: PDFObject) = put(size(), item)
