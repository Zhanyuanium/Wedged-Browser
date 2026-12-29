#if WEDGED_UI_TESTS
    // Compile in an iOS UI testing bundle with WEDGED_UI_TESTS, targeting the
    // installed canonical bundle. The loopback fixture lives only in the runner.
    import Network
    import XCTest
    import UIKit

    @MainActor
    final class ViewportTests: XCTestCase {
        private let app = XCUIApplication(bundleIdentifier: "app.doubao.wedged")

        private func open(_ name: String, port: NWEndpoint.Port) {
            let field = app.textFields.firstMatch
            XCTAssertTrue(field.waitForExistence(timeout: 8))
            field.tap()
            field.typeText("http://127.0.0.1:\(port.rawValue)/\(name)\n")
            let loaded = app.webViews.staticTexts["Page \(name)"].firstMatch.waitForExistence(timeout: 15)
            XCTAssertTrue(loaded, app.alerts.firstMatch.debugDescription)
        }

        private func swipe(_ sign: CGFloat) {
            let root = app.coordinate(withNormalizedOffset: .zero)
            let width = app.frame.width
            let y = app.textFields.firstMatch.frame.midY
            let start = root.withOffset(.init(dx: width * (0.5 - 0.31 * sign), dy: y))
            let end = root.withOffset(.init(dx: width * (0.5 + 0.31 * sign), dy: y))
            start.press(forDuration: 0.04, thenDragTo: end, withVelocity: 1400, thenHoldForDuration: 0)
        }

        func testAddressDismissal() {
            continueAfterFailure = false
            XCUIDevice.shared.orientation = .portrait
            app.launchEnvironment["WEDGED_DB_PATH"] = ":memory:"
            app.launch()
            let field = app.textFields.firstMatch
            XCTAssertTrue(field.waitForExistence(timeout: 12))
            let cancel = app.buttons["Cancel"]
            let outside = app.coordinate(withNormalizedOffset: .init(dx: 0.5, dy: 0.13))
            for action in 0..<4 {
                field.tap()
                XCTAssertTrue(cancel.waitForExistence(timeout: 3))
                XCTAssertTrue(app.keyboards.firstMatch.waitForExistence(timeout: 4))
                switch action {
                case 0: cancel.tap()
                case 1: outside.tap()
                case 2: outside.press(forDuration: 0.05, thenDragTo:
                    app.coordinate(withNormalizedOffset: .init(dx: 0.5, dy: 0.39)))
                default: field.typeText("about:blank\n")
                }
                XCTAssertTrue(cancel.waitForNonExistence(timeout: 4))
                XCTAssertTrue(app.keyboards.firstMatch.waitForNonExistence(timeout: 4))
                XCTAssertTrue(app.buttons["Menu"].waitForExistence(timeout: 4))
            }
        }

        func testSpaceMovement() {
            guard UIDevice.current.userInterfaceIdiom == .phone else { return }
            continueAfterFailure = false
            XCUIDevice.shared.orientation = .landscapeLeft
            defer { XCUIDevice.shared.orientation = .portrait }
            app.launchEnvironment["WEDGED_DB_PATH"] = ":memory:"
            app.launch()
            let personal = app.buttons["Personal"].firstMatch
            XCTAssertTrue(personal.waitForExistence(timeout: 14))
            let start = app.buttons["Close"].firstMatch.frame
            personal.tap()
            let create = app.buttons["New Space"].firstMatch
            XCTAssertTrue(create.waitForExistence(timeout: 5))
            create.tap()
            let name = app.alerts.textFields.firstMatch
            XCTAssertTrue(name.waitForExistence(timeout: 4))
            name.typeText("Secondary")
            app.buttons["Continue"].tap()
            XCTAssertTrue(app.buttons["Secondary"].firstMatch.waitForExistence(timeout: 8))
            let root = app.coordinate(withNormalizedOffset: .zero)
            let from = root.withOffset(.init(dx: 110, dy: 180))
            let to = root.withOffset(.init(dx: 365, dy: 180))
            from.press(forDuration: 0.1, thenDragTo: to, withVelocity: 180, thenHoldForDuration: 1)
            XCTAssertTrue(personal.waitForExistence(timeout: 6))
            XCTAssertEqual(app.buttons["Close"].firstMatch.frame.minX, start.minX, accuracy: 1)
            XCTAssertGreaterThan(app.webViews.firstMatch.frame.minX, start.maxX)
        }

        func testViewport() async throws {
            continueAfterFailure = false
            let server = try fixture()
            defer { server.cancel() }
            for _ in 0..<100 where (server.port?.rawValue ?? 0) == 0 { try await Task.sleep(for: .milliseconds(20)) }
            let port = try XCTUnwrap(server.port)
            XCTAssertGreaterThan(port.rawValue, 0)
            app.launchEnvironment["WEDGED_DB_PATH"] = ":memory:"
            app.launch()
            open("one", port: port)
            app.buttons["New tab"].tap()
            open("two", port: port)
            defer { XCUIDevice.shared.orientation = .portrait }
            if app.frame.width >= 740 {
                app.buttons["Close"].firstMatch.tap()
                XCTAssertTrue(app.buttons["Tabs"].waitForExistence(timeout: 4))
                app.buttons["Tabs"].tap()
                app.buttons["Menu"].tap()
                app.buttons["Inspect Page"].tap()
                XCTAssertTrue(app.buttons["Sources"].waitForExistence(timeout: 5))
                XCUIDevice.shared.orientation = .landscapeLeft
                XCTAssertTrue(app.buttons["Sources"].exists)
            } else {
                let page = app.webViews.firstMatch
                XCTAssertGreaterThan(page.frame.minY, 0)
                page.swipeUp()
                page.swipeUp()
                let rows = app.staticTexts.matching(NSPredicate(format: "label BEGINSWITH 'Row '"))
                let before = try XCTUnwrap(rows.allElementsBoundByIndex.first { $0.isHittable })
                let label = before.label
                let y = before.frame.minY
                XCTAssertNotEqual(label, "Row 0")
                swipe(1)
                XCTAssertTrue(app.staticTexts["Page one"].waitForExistence(timeout: 5))
                swipe(-1)
                XCTAssertTrue(app.staticTexts[label].waitForExistence(timeout: 5))
                XCTAssertEqual(app.staticTexts[label].frame.minY, y, accuracy: 1)
                XCUIDevice.shared.orientation = .landscapeLeft
                XCTAssertTrue(app.staticTexts[label].waitForExistence(timeout: 5))
                if app.frame.width >= 740 {
                    XCTAssertGreaterThan(page.frame.minX, app.textFields.firstMatch.frame.maxX)
                }
            }
        }

        private func fixture() throws -> NWListener {
            let parameters = NWParameters.tcp
            parameters.requiredLocalEndpoint = .hostPort(host: "127.0.0.1", port: .any)
            let listener = try NWListener(using: parameters)
            listener.newConnectionHandler = { connection in
                connection.start(queue: .global())
                connection.receive(minimumIncompleteLength: 16, maximumLength: 4096) { bytes, _, _, _ in
                    let request = String(decoding: bytes ?? Data(), as: UTF8.self)
                    let path: String
                    if request.hasPrefix("GET /one ") { path = "one" }
                    else if request.hasPrefix("GET /two ") { path = "two" }
                    else {
                        connection.cancel()
                        return
                    }
                    let rows = (0..<100).map { "<div>Row \($0)</div>" }.joined()
                    let html = """
                        <!doctype html><meta name="viewport" content="width=device-width,initial-scale=1">
                        <title>Page \(path)</title><style>body{font:30px system-ui;text-align:center}div{height:150px}</style>
                        <h2>Page \(path)</h2>\(rows)
                        """
                    let header =
                        "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: \(html.utf8.count)\r\nConnection: close\r\n\r\n"
                    connection.send(
                        content: Data((header + html).utf8),
                        completion: .contentProcessed { error in
                            if let error { print("Fixture response failed", error) }
                            connection.cancel()
                        })
                }
            }
            listener.start(queue: .global())
            return listener
        }
    }
#endif
