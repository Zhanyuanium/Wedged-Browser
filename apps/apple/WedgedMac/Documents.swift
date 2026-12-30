import WebKit
import WedgedCoreBridge

extension Browser {
  func loadPendingDocument() {
    guard let pendingDocument, c.model != nil, let surface = pool.current else { return }
    self.pendingDocument = nil
    do {
      let document = try LocalDocument(pendingDocument)
      surface.document = document
      try document.load(in: surface.web)
    } catch {
      surface.document = nil
      report(error)
    }
  }
}
