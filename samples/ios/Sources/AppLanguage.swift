import Foundation

/// 앱 표시 언어. 원문은 한국어이고, 중국어를 고르면 `ZhStrings.table` 의 번역으로 바꾼다.
/// 설정 시트에서 고르며, 고른 값은 UserDefaults(`storageKey`)에 남는다.
enum AppLanguage: String, CaseIterable, Identifiable, Sendable {
    case korean = "ko"
    case chinese = "zh-Hans"

    static let storageKey = "appLanguage"

    var id: String { rawValue }

    /// 언어 이름은 그 언어 자체로 보여 준다(번역하지 않는다).
    var displayName: String {
        switch self {
        case .korean: "한국어"
        case .chinese: "中文"
        }
    }

    static var current: AppLanguage {
        UserDefaults.standard.string(forKey: storageKey).flatMap(AppLanguage.init(rawValue:)) ?? .korean
    }
}

/// `L("…")` 의 인자. 보간 값은 따로 모으고, 문장 틀은 `{0}`, `{1}` … 자리표시로 만든다.
/// 그래서 "거부: \(why)" 같은 문장도 틀("거부: {0}")로 번역표를 찾을 수 있다.
struct LocalizedText: ExpressibleByStringInterpolation, Sendable {
    let template: String
    let args: [String]

    init(stringLiteral value: String) {
        template = value
        args = []
    }

    init(stringInterpolation: Interpolation) {
        template = stringInterpolation.template
        args = stringInterpolation.args
    }

    struct Interpolation: StringInterpolationProtocol {
        var template = ""
        var args: [String] = []

        init(literalCapacity: Int, interpolationCount: Int) {}

        mutating func appendLiteral(_ literal: String) { template += literal }

        mutating func appendInterpolation<T>(_ value: T) {
            template += "{\(args.count)}"
            args.append(String(describing: value))
        }
    }
}

/// 한국어 원문을 지금 언어로 바꾼다. 번역이 없으면 원문을 그대로 쓴다.
func L(_ text: LocalizedText) -> String {
    var result = text.template
    if AppLanguage.current == .chinese, let zh = ZhStrings.table[text.template] {
        result = zh
    }
    for (index, arg) in text.args.enumerated() {
        result = result.replacingOccurrences(of: "{\(index)}", with: arg)
    }
    return result
}
