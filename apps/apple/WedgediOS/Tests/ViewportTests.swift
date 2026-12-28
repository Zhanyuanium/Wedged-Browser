#if WEDGED_UI_TESTS
    // Compile in an iOS UI testing bundle with WEDGED_UI_TESTS, targeting the
    // installed canonical bundle. The loopback fixture lives only in the runner.
    import Network
    import XCTest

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
