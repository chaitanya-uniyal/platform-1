// For the table of contents: on which page does each chapter title appear (after the contents page itself)?
// Usage: swift find_pages.swift <file.pdf> <title> [<title> ...]   prints {"title": page, ...} as JSON.
// The contents page is where the FIRST title first occurs; each chapter is its first occurrence after that page.
import Foundation
import PDFKit

let args = CommandLine.arguments
guard args.count >= 3, let doc = PDFDocument(url: URL(fileURLWithPath: args[1])) else { exit(2) }
func pages(_ title: String) -> [Int] {
    doc.findString(title, withOptions: []).compactMap { $0.pages.first }.map { doc.index(for: $0) + 1 }.sorted()
}
let titles = Array(args.dropFirst(2))
let tocPage = pages(titles[0]).first ?? 0
var result: [String: Int] = [:]
for title in titles {
    if let p = pages(title).first(where: { $0 > tocPage }) { result[title] = p }
}
let data = try JSONSerialization.data(withJSONObject: result, options: [.sortedKeys])
print(String(data: data, encoding: .utf8)!)
