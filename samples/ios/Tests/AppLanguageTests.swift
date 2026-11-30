import XCTest
@testable import TeslableSample

/// 표시 언어 전환: 한국어가 기본, 중국어는 번역표로 바꾸고 보간 값은 그대로 끼운다.
final class AppLanguageTests: XCTestCase {
    private var saved: String?

    override func setUp() {
        super.setUp()
        saved = UserDefaults.standard.string(forKey: AppLanguage.storageKey)
    }

    override func tearDown() {
        UserDefaults.standard.set(saved, forKey: AppLanguage.storageKey)
        super.tearDown()
    }

    private func use(_ language: AppLanguage?) {
        UserDefaults.standard.set(language?.rawValue, forKey: AppLanguage.storageKey)
    }

    func testKoreanIsDefaultAndKeepsOriginalText() {
        use(nil)
        let why = "timeout"
        XCTAssertEqual(L("거부: \(why)"), "거부: timeout")
        XCTAssertEqual(L("연결됨"), "연결됨")
    }

    func testChineseTranslatesPlainAndInterpolatedText() {
        use(.chinese)
        let why = "timeout"
        XCTAssertEqual(L("연결됨"), "已连接")
        XCTAssertEqual(L("거부: \(why)"), "拒绝: timeout")
    }

    func testChineseKeepsArgumentOrderForSeveralValues() {
        use(.chinese)
        let s = 125
        XCTAssertEqual(L("\(s / 60)분 \(s % 60)초 전"), "2 分 5 秒前")
    }

    func testMissingTranslationFallsBackToKorean() {
        use(.chinese)
        XCTAssertEqual(L("번역표에 없는 문장 \(1)"), "번역표에 없는 문장 1")
    }

    func testEveryTableValueKeepsTheKeyPlaceholders() {
        let placeholder = try! NSRegularExpression(pattern: #"\{\d+\}"#)
        func marks(_ s: String) -> [String] {
            placeholder.matches(in: s, range: NSRange(s.startIndex..., in: s))
                .map { String(s[Range($0.range, in: s)!]) }.sorted()
        }
        for (ko, zh) in ZhStrings.table {
            XCTAssertEqual(marks(ko), marks(zh), "placeholders differ for: \(ko)")
        }
    }
}

/// 首页速度：mph → km/h，优先 speed_float。
final class ClusterSpeedTests: XCTestCase {
    private func reading(_ fields: [(String, String)]) -> StateReading {
        StateReading(category: .drive, outcome: .success, at: Date(), durationMs: 0,
                     fields: fields.map { StateField(label: $0.0, value: $0.1) })
    }

    func testConvertsMphToKmhPreferringSpeedFloat() {
        XCTAssertEqual(ClusterState.kmh(reading([("speed", "62 (x)"), ("speed_float", "62.1371 (x)")])), "100")
        XCTAssertEqual(ClusterState.kmh(reading([("speed", "30 (x)"), ("speed_float", "—")])), "48")
        XCTAssertNil(ClusterState.kmh(reading([("speed", "—"), ("speed_float", "—")])))
    }
}
