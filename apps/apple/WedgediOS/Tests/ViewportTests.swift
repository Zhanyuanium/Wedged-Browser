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
            if !app.buttons["Cancel"].exists { edit() }
            let field = app.textFields.firstMatch
            XCTAssertTrue(field.waitForExistence(timeout: 8))
            field.typeText("http://127.0.0.1:\(port.rawValue)/\(name)\n")
            let loaded = app.webViews.staticTexts["Page \(name)"].firstMatch.waitForExistence(timeout: 15)
            XCTAssertTrue(loaded, app.alerts.firstMatch.debugDescription)
        }

        private func swipe(_ sign: CGFloat) {
            let root = app.coordinate(withNormalizedOffset: .zero)
            let width = app.frame.width
            let y = app.buttons["Address"].firstMatch.frame.midY
            let start = root.withOffset(.init(dx: width * (0.5 - 0.19 * sign), dy: y))
            let end = root.withOffset(.init(dx: width * (0.5 + 0.31 * sign), dy: y))
            start.press(forDuration: 0.04, thenDragTo: end, withVelocity: 1400, thenHoldForDuration: 0)
        }

        private func edit() {
            let address = app.buttons["Address"].firstMatch
            XCTAssertTrue(address.waitForExistence(timeout: 12))
            address.tap()
        }

        private func capture(_ name: String) {
            let photo = XCTAttachment(screenshot: XCUIScreen.main.screenshot())
            photo.name = name
            photo.lifetime = .keepAlways
            add(photo)
        }

        func testPanelAndMenus() {
            continueAfterFailure = false
            XCUIDevice.shared.orientation = .portrait
            defer { XCUIDevice.shared.orientation = .portrait }
            app.launchEnvironment["WEDGED_DB_PATH"] = ":memory:"
            app.launch()
            edit()
            XCTAssertTrue(app.keyboards.firstMatch.waitForExistence(timeout: 5))
            app.textFields.firstMatch.typeText("https://github.com")
            capture("keyboard")
            app.textFields.firstMatch.typeText("\n")
            let address = app.buttons["Address"].firstMatch
            XCTAssertTrue(address.waitForExistence(timeout: 5))
            _ = app.webViews.links.firstMatch.waitForExistence(timeout: 10)
            _ = app.webViews.buttons.firstMatch.waitForExistence(timeout: 5)
            capture("portrait")
            app.buttons["More"].firstMatch.tap()
            let page = app.buttons["This Page"].firstMatch
            XCTAssertTrue(page.waitForExistence(timeout: 4))
            capture("more")
            page.tap()
            XCTAssertTrue(app.buttons["Developer Tools"].firstMatch.waitForExistence(timeout: 4))
            capture("page")
            app.coordinate(withNormalizedOffset: .init(dx: 0.05, dy: 0.15)).tap()
            if app.frame.width < 740 {
                address.swipeUp()
                let handle = app.buttons["Close Tab List"].firstMatch
                XCTAssertTrue(handle.waitForExistence(timeout: 4))
                capture("panel")
                app.coordinate(withNormalizedOffset: .init(dx: 0.5, dy: 0.13)).tap()
                XCTAssertTrue(handle.waitForNonExistence(timeout: 4) || !handle.isHittable)
            }
            XCUIDevice.shared.orientation = .landscapeLeft
            XCTAssertTrue(app.buttons["Personal"].firstMatch.waitForExistence(timeout: 5))
            capture("landscape")
        }

        func testWorkspaceAndShortcutEntry() {
            continueAfterFailure = false
            XCUIDevice.shared.orientation = .portrait
            app.launchEnvironment["WEDGED_DB_PATH"] = ":memory:"
            app.launch()
            edit()
            let field = app.textFields.firstMatch
            XCTAssertTrue(field.waitForExistence(timeout: 5))
            field.typeText("https://www.iana.org/help/example-domains\n")
            XCTAssertTrue(app.webViews.staticTexts["Example Domains"].firstMatch.waitForExistence(timeout: 20))
            func openWorkspace() {
                app.buttons["More"].firstMatch.tap()
                app.buttons["This Page"].firstMatch.tap()
                app.buttons["Install as Web App"].firstMatch.tap()
                XCTAssertTrue(app.buttons["Create Shortcut"].firstMatch.waitForExistence(timeout: 5))
                capture("shortcut-entry")
                app.buttons["Open as Web App"].firstMatch.tap()
            }
            // The transient exit banner hides after four seconds. Exercise it
            // before waiting for an independent network load on re-entry.
            openWorkspace()
            let close = app.buttons["Close Window"].firstMatch
            XCTAssertTrue(close.waitForExistence(timeout: 3))
            close.tap()
            let address = app.buttons["Address"].firstMatch
            XCTAssertTrue(address.waitForExistence(timeout: 5))
            openWorkspace()
            XCTAssertTrue(address.waitForNonExistence(timeout: 5))
            XCTAssertTrue(app.webViews.staticTexts["Example Domains"].firstMatch.waitForExistence(timeout: 20))
            capture("workspace")
        }

        func testAddressDismissal() {
            continueAfterFailure = false
            XCUIDevice.shared.orientation = .portrait
            app.launchEnvironment["WEDGED_DB_PATH"] = ":memory:"
            app.launch()
            let field = app.textFields.firstMatch
            let cancel = app.buttons["Cancel"]
            let outside = app.coordinate(withNormalizedOffset: .init(dx: 0.5, dy: 0.13))
            for action in 0..<4 {
                edit()
                XCTAssertTrue(cancel.waitForExistence(timeout: 3))
                XCTAssertTrue(app.keyboards.firstMatch.waitForExistence(timeout: 4))
                switch action {
                case 0: cancel.tap()
                case 1: outside.tap()
                case 2:
                    outside.press(
                        forDuration: 0.05,
                        thenDragTo:
                            app.coordinate(withNormalizedOffset: .init(dx: 0.5, dy: 0.39)))
                default: field.typeText("about:blank\n")
                }
                XCTAssertTrue(cancel.waitForNonExistence(timeout: 4))
                XCTAssertTrue(app.keyboards.firstMatch.waitForNonExistence(timeout: 4))
                XCTAssertTrue(app.buttons["More"].waitForExistence(timeout: 4))
            }
        }

        func testLandscapeSidebarTracksCameraSide() async throws {
            guard UIDevice.current.userInterfaceIdiom == .phone else { return }
            defer { XCUIDevice.shared.orientation = .portrait }
            XCUIDevice.shared.orientation = .landscapeLeft
            app.launchEnvironment["WEDGED_DB_PATH"] = ":memory:"
            app.launch()
            let page = app.webViews.firstMatch
            XCTAssertTrue(page.waitForExistence(timeout: 12))
            guard app.frame.width >= 740 else { return }
            let left = page.frame
            capture("camera-left")
            XCUIDevice.shared.orientation = .landscapeRight
            for _ in 0..<40 {
                let current = page.frame
                if abs(current.width - left.width) < 1, current.minX < left.minX - 20 { break }
                try await Task.sleep(for: .milliseconds(100))
            }
            XCTAssertLessThan(page.frame.minX, left.minX - 20)
            capture("camera-right")
            XCTAssertEqual(page.frame.width, left.width, accuracy: 1)
            XCTAssertEqual(left.maxX, app.frame.maxX, accuracy: 1)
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
            let start = app.buttons["Address"].firstMatch.frame
            let create = app.buttons["New Space"].firstMatch
            XCTAssertTrue(create.waitForExistence(timeout: 5))
            create.tap()
            let name = app.alerts.textFields.firstMatch
            XCTAssertTrue(name.waitForExistence(timeout: 4))
            name.typeText("Secondary")
            app.buttons["Confirm"].tap()
            XCTAssertTrue(app.buttons["Secondary"].firstMatch.waitForExistence(timeout: 8))
            let root = app.coordinate(withNormalizedOffset: .zero)
            let from = root.withOffset(.init(dx: 110, dy: 180))
            let to = root.withOffset(.init(dx: 365, dy: 180))
            from.press(forDuration: 0.1, thenDragTo: to, withVelocity: 180, thenHoldForDuration: 1)
            XCTAssertTrue(personal.waitForExistence(timeout: 6))
            XCTAssertEqual(app.buttons["Address"].firstMatch.frame.minX, start.minX, accuracy: 1)
            XCTAssertGreaterThan(app.webViews.firstMatch.frame.minX, start.maxX)
        }

        func testFailedNavigationOffersRetry() async throws {
            continueAfterFailure = false
            let (server, port) = try await fixture()
            defer { server.cancel() }
            app.launchEnvironment["WEDGED_DB_PATH"] = ":memory:"
            app.launch()
            if !app.buttons["Cancel"].exists { edit() }
            // The loopback fixture speaks plain HTTP, never TLS.
            app.textFields.firstMatch.typeText("https://127.0.0.1:\(port.rawValue)/one\n")
            let retry = app.buttons["Retry"]
            XCTAssertTrue(retry.waitForExistence(timeout: 15))
            retry.tap()
            XCTAssertTrue(app.buttons["Dismiss"].waitForExistence(timeout: 15))
            app.buttons["Dismiss"].tap()
            XCTAssertTrue(retry.waitForNonExistence(timeout: 3))
            open("one", port: port)
        }

        private func rotate(to orientation: UIDeviceOrientation) async throws {
            XCUIDevice.shared.orientation = orientation
            // The orientation notification arrives before UIKit finishes
            // rotating. Wait for a stable, axis-aligned control in the new window.
            let more = app.buttons["More"].firstMatch
            for _ in 0..<30 {
                try await Task.sleep(for: .milliseconds(100))
                let bounds = app.frame
                let button = more.frame
                if (bounds.width > bounds.height) == orientation.isLandscape,
                   abs(button.height - 44) < 0.5, abs(button.width - 44) < 0.5,
                   bounds.contains(button), button.midY > bounds.midY { return }
            }
            XCTFail("Rotation did not settle")
        }

        func testMemoryDelaySliders() {
            continueAfterFailure = false
            XCUIDevice.shared.orientation = .portrait
            app.launchEnvironment["WEDGED_DB_PATH"] = ":memory:"
            app.launch()
            let more = app.buttons["More"].firstMatch
            XCTAssertTrue(more.waitForExistence(timeout: 10))
            func settings() {
                more.tap()
                app.buttons["Settings"].firstMatch.tap()
            }
            settings()
            let suspend = app.sliders["memory.suspendAfterSeconds"]
            let dispose = app.sliders["memory.disposeAfterSeconds"]
            XCTAssertTrue(suspend.waitForExistence(timeout: 5))
            XCTAssertEqual(suspend.value as? String, "5 minutes")
            XCTAssertEqual(dispose.value as? String, "30 minutes")
            suspend.adjust(toNormalizedSliderPosition: 0)
            dispose.adjust(toNormalizedSliderPosition: 1)
            app.buttons["Done"].firstMatch.tap()
            settings()
            XCTAssertEqual(suspend.value as? String, "1 minute")
            XCTAssertEqual(dispose.value as? String, "2 hours")
            suspend.adjust(toNormalizedSliderPosition: 0.67)
            XCTAssertEqual(suspend.value as? String, "15 minutes")
            capture("memory-delays")
        }

        func testFloatingToolbarMargins() async throws {
            guard UIDevice.current.userInterfaceIdiom == .phone else { return }
            continueAfterFailure = false
            defer { XCUIDevice.shared.orientation = .portrait }
            XCUIDevice.shared.orientation = .portrait
            app.launchEnvironment["WEDGED_DB_PATH"] = ":memory:"
            app.launch()
            let more = app.buttons["More"].firstMatch
            XCTAssertTrue(more.waitForExistence(timeout: 10))
            func check(_ name: String, portrait: Bool) {
                let back = app.buttons["Back"].firstMatch.frame
                let right = more.frame
                capture(name)
                XCTAssertEqual(app.frame.maxY - right.maxY, 16, accuracy: 1)
                XCTAssertEqual(back.maxY, right.maxY, accuracy: 1)
                if portrait {
                    XCTAssertEqual(back.minX, 16, accuracy: 1)
                    XCTAssertEqual(app.frame.maxX - right.maxX, 16, accuracy: 1)
                }
            }
            XCTAssertTrue(app.staticTexts["Wedged"].firstMatch.waitForExistence(timeout: 8))
            check("portrait-bottom", portrait: true)
            try await rotate(to: .landscapeLeft)
            if app.frame.width >= 740 {
                more.tap()
                app.buttons["Close Sidebar"].firstMatch.tap()
            }
            check("landscape-bottom", portrait: false)
            try await rotate(to: .portrait)
            more.tap()
            app.buttons["Settings"].firstMatch.tap()
            app.swipeUp(velocity: .slow)
            app.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Address bar position'")).firstMatch.tap()
            app.buttons["Top"].firstMatch.tap()
            app.buttons["Done"].firstMatch.tap()
            XCTAssertLessThan(app.buttons["Address"].firstMatch.frame.midY, app.frame.midY)
            check("portrait-top", portrait: true)
            try await rotate(to: .landscapeLeft)
            check("landscape-top", portrait: false)
        }

        func testSlowTopAddressScroll() async throws {
            guard UIDevice.current.userInterfaceIdiom == .phone else { return }
            continueAfterFailure = false
            XCUIDevice.shared.orientation = .portrait
            let (server, port) = try await fixture()
            defer { server.cancel() }
            app.launchEnvironment["WEDGED_DB_PATH"] = ":memory:"
            app.launch()
            XCTAssertTrue(app.staticTexts["Wedged"].firstMatch.waitForExistence(timeout: 10))
            app.buttons["More"].firstMatch.tap()
            app.buttons["Settings"].firstMatch.tap()
            app.swipeUp(velocity: .slow)
            app.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Address bar position'")).firstMatch.tap()
            app.buttons["Top"].firstMatch.tap()
            app.buttons["Done"].firstMatch.tap()
            open("color", port: port)
            let address = app.buttons["Address"].firstMatch
            let initial = address.frame
            XCTAssertLessThan(initial.midY, app.frame.midY)
            let from = app.coordinate(withNormalizedOffset: .init(dx: 0.5, dy: 0.62))
            let to = from.withOffset(.init(dx: 0, dy: -104))
            capture("slow-start")
            from.press(forDuration: 0.1, thenDragTo: to, withVelocity: 36, thenHoldForDuration: 0.5)
            capture("slow-compact")
            XCTAssertLessThan(address.frame.width, initial.width)
            to.press(forDuration: 0.1, thenDragTo: from, withVelocity: 36, thenHoldForDuration: 0.5)
            capture("slow-end")
            XCTAssertEqual(address.frame.width, initial.width, accuracy: 1)
        }

        func testStatusBarBackdrop() async throws {
            guard UIDevice.current.userInterfaceIdiom == .phone else { return }
            continueAfterFailure = false
            XCUIDevice.shared.orientation = .portrait
            defer { XCUIDevice.shared.orientation = .portrait }
            let (server, port) = try await fixture()
            defer { server.cancel() }
            app.launchEnvironment["WEDGED_DB_PATH"] = ":memory:"
            for name in ["color", "dark"] {
                app.launch()
                open(name, port: port)
                let page = app.webViews.firstMatch
                XCTAssertEqual(page.frame.minY, app.frame.minY, accuracy: 1)
                capture("\(name)-rest")
                page.swipeUp()
                capture("\(name)-scroll")
            }
            try await rotate(to: .landscapeRight)
            capture("landscape")
        }

        func testViewport() async throws {
            continueAfterFailure = false
            XCUIDevice.shared.orientation = .portrait
            let (server, port) = try await fixture()
            defer { server.cancel() }
            XCTAssertGreaterThan(port.rawValue, 0)
            app.launchEnvironment["WEDGED_DB_PATH"] = ":memory:"
            app.launch()
            open("one", port: port)
            if app.frame.width < 740 {
                app.buttons["More"].firstMatch.tap()
                app.buttons["Open Tab List"].firstMatch.tap()
            }
            app.buttons["New Tab"].firstMatch.tap()
            open("two", port: port)
            defer { XCUIDevice.shared.orientation = .portrait }
            if app.frame.width >= 740 {
                app.buttons["More"].firstMatch.tap()
                app.buttons["This Page"].firstMatch.tap()
                app.buttons["Developer Tools"].firstMatch.tap()
                XCTAssertTrue(app.buttons["Sources"].waitForExistence(timeout: 5))
                XCUIDevice.shared.orientation = .landscapeLeft
                XCTAssertTrue(app.buttons["Sources"].exists)
            } else {
                let page = app.webViews.firstMatch
                XCTAssertGreaterThan(app.buttons["Address"].frame.minY, page.frame.midY)
                let footer = page.buttons["Page footer"].firstMatch
                XCTAssertTrue(footer.waitForExistence(timeout: 4))
                XCTAssertLessThanOrEqual(footer.frame.maxY, app.buttons["Address"].frame.minY)
                capture("web-clearance")
                let restingWidth = app.buttons["Address"].frame.width
                page.swipeUp()
                page.swipeUp()
                let rows = app.staticTexts.matching(NSPredicate(format: "label BEGINSWITH 'Row '"))
                capture("deep-scroll")
                XCTAssertLessThan(app.buttons["Address"].frame.width, restingWidth * 0.75)
                XCTAssertLessThanOrEqual(footer.frame.maxY, app.buttons["Address"].frame.minY)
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
                    XCTAssertGreaterThan(page.frame.minX, app.buttons["Address"].firstMatch.frame.maxX)
                }
            }
        }

        func testSidebarHandleWinsOverBackNavigation() async throws {
            guard UIDevice.current.userInterfaceIdiom == .phone else { return }
            continueAfterFailure = false
            let (server, port) = try await fixture()
            defer { server.cancel(); XCUIDevice.shared.orientation = .portrait }
            app.launchEnvironment["WEDGED_DB_PATH"] = ":memory:"
            let sidebar = app.buttons["Personal"].firstMatch
            func collapse() {
                app.buttons["More"].firstMatch.tap()
                app.buttons["Close Sidebar"].firstMatch.tap()
                XCTAssertTrue(sidebar.waitForNonExistence(timeout: 5))
            }
            func swipeFromLeft(y: CGFloat) {
                let start = app.coordinate(withNormalizedOffset: .init(dx: 0, dy: y))
                start.press(forDuration: 0.03, thenDragTo: start.withOffset(.init(dx: app.frame.width * 0.8, dy: 0)),
                            withVelocity: 1300, thenHoldForDuration: 0)
            }
            for orientation in [UIDeviceOrientation.landscapeLeft, .landscapeRight] {
                XCUIDevice.shared.orientation = orientation
                app.launch()
                guard app.frame.width >= 740 else { return }
                open("one", port: port)
                app.webViews.links["Next page"].firstMatch.tap()
                XCTAssertTrue(app.webViews.staticTexts["Page two"].firstMatch.waitForExistence(timeout: 8))
                XCTAssertTrue(app.buttons["Back"].firstMatch.isEnabled)
                collapse()
                swipeFromLeft(y: 0.5)
                XCTAssertTrue(sidebar.waitForExistence(timeout: 5))
                XCTAssertTrue(app.webViews.staticTexts["Page two"].firstMatch.exists)
                XCTAssertTrue(app.buttons["Back"].firstMatch.isEnabled)
                capture(orientation == .landscapeLeft ? "reveal-camera-left" : "reveal-camera-right")
            }
            collapse()
            // WebKit owns this edge. Whether it commits or cancels its
            // interactive history preview, the sidebar must stay closed.
            swipeFromLeft(y: 0.2)
            capture("outside-handle")
            XCTAssertFalse(sidebar.exists)
        }

        func testCollapsedSidebarPassesWebInputAndRevealsFromEdge() async throws {
            continueAfterFailure = false
            let (server, port) = try await fixture()
            defer { server.cancel(); XCUIDevice.shared.orientation = .portrait }
            XCUIDevice.shared.orientation = .landscapeLeft
            app.launchEnvironment["WEDGED_DB_PATH"] = ":memory:"
            app.launch()
            open("edge", port: port)
            let root = app.coordinate(withNormalizedOffset: .zero)
            let page = app.webViews.firstMatch
            let sidebar = app.buttons["Personal"].firstMatch
            func collapse() {
                XCTAssertTrue(sidebar.waitForExistence(timeout: 5))
                app.buttons["More"].firstMatch.tap()
                app.buttons["Close Sidebar"].firstMatch.tap()
                XCTAssertTrue(sidebar.waitForNonExistence(timeout: 5))
            }
            collapse()
            let button = page.buttons["Edge 0"]
            XCTAssertTrue(button.waitForExistence(timeout: 5))
            capture("collapsed-edge")
            let rect = button.frame
            XCTAssertEqual(rect.minX, page.frame.minX, accuracy: 1)
            XCTAssertEqual(rect.width, 48, accuracy: 1)
            XCTAssertEqual(rect.height, 44, accuracy: 1)
            // Use physical points instead of XCUIElement.tap(), which can
            // choose a different hittable point when chrome covers the button.
            let taps = [CGPoint(x: 103, y: 179), CGPoint(x: 90, y: 195), CGPoint(x: 76, y: 180),
                        CGPoint(x: rect.minX + 2, y: rect.midY), CGPoint(x: rect.maxX - 2, y: rect.midY)]
            for (index, point) in taps.enumerated() {
                let x = min(rect.maxX - 2, max(rect.minX + 2, point.x))
                root.withOffset(.init(dx: x, dy: point.y)).tap()
                XCTAssertTrue(page.buttons["Edge \(index + 1)"].waitForExistence(timeout: 3), "Tap \(x), \(point.y)")
                XCTAssertFalse(sidebar.exists)
            }
            let start = root.withOffset(.init(dx: rect.midX, dy: rect.midY))
            start.press(forDuration: 0.05, thenDragTo: start.withOffset(.init(dx: 2, dy: -140)),
                        withVelocity: 700, thenHoldForDuration: 0)
            XCTAssertTrue(page.staticTexts["Scrolled"].waitForExistence(timeout: 4))
            XCTAssertFalse(sidebar.exists)
            for x: CGFloat in [50, 67, 90] {
                let edge = root.withOffset(.init(dx: x, dy: 180))
                edge.press(forDuration: 0.05, thenDragTo: root.withOffset(.init(dx: 340, dy: 182)),
                           withVelocity: 650, thenHoldForDuration: 0)
                XCTAssertTrue(sidebar.waitForExistence(timeout: 5), "Reveal from x=\(x)")
                XCTAssertGreaterThan(page.frame.minX, 200)
                if x != 90 { collapse() }
            }
        }

        func testLandscapeWebInputAndDownload() async throws {
            continueAfterFailure = false
            let (server, port) = try await fixture()
            defer { server.cancel(); XCUIDevice.shared.orientation = .portrait }
            XCUIDevice.shared.orientation = .landscapeLeft
            app.launchEnvironment["WEDGED_DB_PATH"] = ":memory:"
            app.launch()
            open("one", port: port)
            let page = app.webViews.firstMatch
            let button = page.buttons["Tap probe"]
            XCTAssertTrue(button.waitForExistence(timeout: 4))
            button.tap()
            XCTAssertTrue(page.buttons["Tapped"].waitForExistence(timeout: 4))
            page.links["Get binary"].tap()
            app.buttons["More"].firstMatch.tap()
            app.buttons["Downloads"].firstMatch.tap()
            let files = app.staticTexts.matching(NSPredicate(format: "label BEGINSWITH 'probe' AND label ENDSWITH '.bin'"))
            XCTAssertTrue(files.firstMatch.waitForExistence(timeout: 5))
            XCTAssertTrue(app.staticTexts["Completed"].waitForExistence(timeout: 5))
            app.buttons["Done"].tap()
            page.textFields.firstMatch.tap()
            XCTAssertTrue(app.keyboards.firstMatch.waitForExistence(timeout: 4))
            page.textFields.firstMatch.typeText("Wedged\n")
            XCTAssertTrue(app.keyboards.firstMatch.waitForNonExistence(timeout: 4))
            page.swipeUp()
            XCTAssertFalse(page.buttons["Tapped"].isHittable)
            XCTAssertFalse(app.alerts.firstMatch.exists)
        }

        func testSidebarResizeKeepsTabRowsInsidePanel() async throws {
            continueAfterFailure = false
            let (server, port) = try await fixture()
            defer { server.cancel(); XCUIDevice.shared.orientation = .portrait }
            XCUIDevice.shared.orientation = .landscapeLeft
            app.launchEnvironment["WEDGED_DB_PATH"] = ":memory:"
            app.launch()
            let page = app.webViews.firstMatch
            XCTAssertTrue(page.waitForExistence(timeout: 12))
            guard app.frame.width >= 740 else { return }
            open("one", port: port)
            let newTab = app.buttons["New Tab"].firstMatch
            XCTAssertTrue(newTab.waitForExistence(timeout: 5))
            newTab.tap()
            open("two", port: port)

            let root = app.coordinate(withNormalizedOffset: .zero)
            for targetDelta: CGFloat in [92, -124, 56] {
                let borderX = page.frame.minX - 16
                let from = root.withOffset(.init(dx: borderX, dy: app.frame.midY))
                let to = root.withOffset(.init(dx: max(220, min(450, borderX + targetDelta)), dy: app.frame.midY))
                from.press(forDuration: 0.05, thenDragTo: to, withVelocity: 420, thenHoldForDuration: 0.15)
                let limitX = page.frame.minX
                for label in ["Page one", "Page two", "New Tab"] {
                    let row = app.buttons.matching(NSPredicate(format: "label CONTAINS %@", label)).firstMatch
                    if row.exists {
                        XCTAssertLessThanOrEqual(row.frame.maxX, limitX + 1,
                                                 "Row '\(label)' overflowed sidebar limit \(limitX): \(row.frame)")
                    }
                }
            }
            capture("sidebar-resized-rows")
        }

        private func fixture() async throws -> (NWListener, NWEndpoint.Port) {
            let parameters = NWParameters.tcp
            parameters.requiredLocalEndpoint = .hostPort(host: "127.0.0.1", port: .any)
            let listener = try NWListener(using: parameters)
            listener.newConnectionHandler = { connection in
                connection.start(queue: .global())
                connection.receive(minimumIncompleteLength: 16, maximumLength: 4096) { bytes, _, _, _ in
                    let request = String(decoding: bytes ?? Data(), as: UTF8.self)
                    let path: String
                    if request.hasPrefix("GET /probe.bin ") {
                        let header = "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Disposition: attachment; filename=probe.bin\r\nContent-Length: 4\r\nConnection: close\r\n\r\n"
                        connection.send(content: Data(header.utf8) + Data([0, 1, 254, 255]),
                                        completion: .contentProcessed { _ in connection.cancel() })
                        return
                    } else if request.hasPrefix("GET /color ") {
                        path = "color"
                    } else if request.hasPrefix("GET /dark ") {
                        path = "dark"
                    } else if request.hasPrefix("GET /edge ") {
                        path = "edge"
                    } else if request.hasPrefix("GET /one ") {
                        path = "one"
                    } else if request.hasPrefix("GET /two ") {
                        path = "two"
                    } else {
                        connection.cancel()
                        return
                    }
                    let rows = (0..<100).map { "<div>Row \($0)</div>" }.joined()
                    let edge = path == "edge" ? """
                        <button style="position:fixed;left:0;top:160px;width:48px;height:44px;padding:0"
                          onclick="this.textContent='Edge '+(++hits)">Edge 0</button>
                        <span id="probe" style="position:fixed;top:20px;right:0"></span>
                        <script>let hits=0; onscroll=()=>{if(scrollY>70)probe.textContent='Scrolled'}</script>
                        """ : ""
                    let next = path == "one" ? #"<a href="/two">Next page</a>"# : ""
                    let html: String
                    if path == "color" || path == "dark" {
                        let style = path == "dark" ? "background:#101526;color:white"
                            : "background:repeating-linear-gradient(125deg,#fc4593,#415aff 200px,#00eec3 400px,#fc4593 600px)"
                        let lines = (0..<120).map { "<div>QA Color Scroll \($0)</div>" }.joined()
                        html = """
                            <meta name="viewport" content="width=device-width"><title>Page \(path)</title>
                            <style>body{margin:0;\(style)}div{height:80px;border-bottom:1px solid}</style>
                            \(lines)<span style="position:fixed;bottom:120px;right:0">Page \(path)</span>
                            """
                    } else {
                        html = """
                            <!doctype html><meta name="viewport" content="width=device-width,initial-scale=1">
                            <title>Page \(path)</title><style>body{font:30px system-ui;text-align:center}div{height:150px}</style>
                            <button style="position:fixed;bottom:0;left:25%;width:50%;height:38px">Page footer</button>
                            <h2>Page \(path)</h2>\(edge)\(next)
                            <button onclick="this.textContent='Tapped'">Tap probe</button>
                            <a href="/probe.bin">Get binary</a>
                            <input onkeydown="if(event.key==='Enter')this.blur()">\(rows)
                            """
                    }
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
            for _ in 0..<100 {
                if let port = listener.port, port.rawValue != 0 { return (listener, port) }
                try await Task.sleep(for: .milliseconds(20))
            }
            listener.cancel()
            throw URLError(.cannotConnectToHost)
        }
    }
#endif
