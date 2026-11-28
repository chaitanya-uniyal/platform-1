// Renders pages of a PDF to PNG images (for checking the book visually), with macOS's own PDFKit: no install.
// Usage: swift render_pages.swift <file.pdf> <out-dir> <page> [<page> ...]   (pages count from 1; "all" = every page)
import AppKit
import PDFKit

let args = CommandLine.arguments
guard args.count >= 4, let doc = PDFDocument(url: URL(fileURLWithPath: args[1])) else {
    FileHandle.standardError.write("usage: render_pages.swift <file.pdf> <out-dir> <page>... | all\n".data(using: .utf8)!)
    exit(2)
}
let out = URL(fileURLWithPath: args[2], isDirectory: true)
try? FileManager.default.createDirectory(at: out, withIntermediateDirectories: true)
let pages: [Int] = args[3] == "all" ? Array(1...doc.pageCount) : args.dropFirst(3).compactMap { Int($0) }
print("pages in document: \(doc.pageCount)")
for n in pages where n >= 1 && n <= doc.pageCount {
    guard let page = doc.page(at: n - 1) else { continue }
    let box = page.bounds(for: .mediaBox)
    let scale: CGFloat = 1.6
    let size = NSSize(width: box.width * scale, height: box.height * scale)
    let image = NSImage(size: size)
    image.lockFocus()
    NSColor.white.set()
    NSRect(origin: .zero, size: size).fill()
    let ctx = NSGraphicsContext.current!.cgContext
    ctx.scaleBy(x: scale, y: scale)
    page.draw(with: .mediaBox, to: ctx)
    image.unlockFocus()
    let rep = NSBitmapImageRep(data: image.tiffRepresentation!)!
    let png = rep.representation(using: .png, properties: [:])!
    let file = out.appendingPathComponent(String(format: "page-%03d.png", n))
    try png.write(to: file)
    print("wrote \(file.path)")
}
