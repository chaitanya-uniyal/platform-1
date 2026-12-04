// Prints the text of a PDF (macOS PDFKit; no install). Usage: swift pdf_text.swift <file.pdf>
import Foundation
import PDFKit

guard CommandLine.arguments.count == 2, let doc = PDFDocument(url: URL(fileURLWithPath: CommandLine.arguments[1])) else { exit(2) }
print(doc.string ?? "")
