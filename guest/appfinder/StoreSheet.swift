// SPDX-License-Identifier: GPL-3.0-or-later
import SwiftUI
import StoreKit

// Present Apple's product page as a modal, never in an embedded web view.
// The only input is an App Store item ID. The system owns the storefront,
// account, price, consent, delivery and any messages on the sheet.
@MainActor
final class StoreSheet: NSObject, ObservableObject, SKStoreProductViewControllerDelegate,
                        UIAdaptivePresentationControllerDelegate {
    enum State { case idle, loading, presented, failed(String) }
    @Published private(set) var state = State.idle
    private var current: SKStoreProductViewController?

    var busy: Bool { current != nil }

    func show(_ id: Int64) {
        guard current == nil, id > 0 else { return }
        let active = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
            .filter { $0.activationState == .foregroundActive && $0.keyWindow != nil }
        guard UIApplication.shared.applicationState == .active, active.count == 1,
              let root = active[0].keyWindow?.rootViewController,
              root.viewIfLoaded?.window != nil, root.presentedViewController == nil else {
            state = .failed("Return to App Finder and try again.")
            return
        }
        let product = SKStoreProductViewController()
        product.delegate = self
        current = product
        state = .loading
        let parameters = [SKStoreProductParameterITunesItemIdentifier: NSNumber(value: id)]
        product.loadProduct(withParameters: parameters) { [weak self, weak product, weak root] loaded, error in
            let failure = error as NSError?
            let unavailable = failure?.domain == SKErrorDomain &&
                failure?.code == SKError.Code.storeProductNotAvailable.rawValue
            DispatchQueue.main.async {
                guard let self, let product, self.current === product, case .loading = self.state else { return }
                guard loaded else {
                    self.finish(.failed(unavailable
                        ? "This app is unavailable in the current App Store region."
                        : "StoreKit couldn’t load the page. Try the App Store or Apple’s web page."))
                    return
                }
                guard UIApplication.shared.applicationState == .active,
                      let root, let window = root.viewIfLoaded?.window, window.isKeyWindow,
                      window.windowScene?.activationState == .foregroundActive,
                      window.rootViewController === root, root.presentedViewController == nil else {
                    self.finish(.failed("Return to App Finder and try again."))
                    return
                }
                // Mark the transition before presenting. On compact screens
                // a full-screen presentation can hide the details view.
                self.state = .presented
                root.present(product, animated: true)
                guard product.presentingViewController != nil else {
                    self.finish(.failed("StoreKit couldn’t show the page. Try the App Store."))
                    return
                }
                product.presentationController?.delegate = self
            }
        }
        // The API has no cancellation handler. A late reply from a stalled
        // request must not open a page over a different search or retry.
        DispatchQueue.main.asyncAfter(deadline: .now() + 30) { [weak self, weak product] in
            guard let self, let product, self.current === product, case .loading = self.state else { return }
            self.finish(.failed("StoreKit timed out. Try the App Store or Apple’s web page."))
        }
    }

    func cancelLoading() {
        if case .loading = state { finish(.idle) }
    }

    func productViewControllerDidFinish(_ controller: SKStoreProductViewController) {
        guard current === controller else { return }
        controller.dismiss(animated: true)
        finish(.idle)
    }

    func presentationControllerDidDismiss(_ controller: UIPresentationController) {
        if controller.presentedViewController === current { finish(.idle) }
    }

    private func finish(_ next: State) {
        current?.delegate = nil
        current = nil
        state = next
    }
}
