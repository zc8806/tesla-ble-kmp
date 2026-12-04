import XCTest
@testable import TeslableSample

final class AccelerationTimerTests: XCTestCase {
    func testAutoArmsAtZeroAndInterpolatesMilestonesTo200() {
        var engine = AccelerationEngine()
        XCTAssertEqual(engine.phase, .waitingForStop)

        // 刹停进入就绪
        XCTAssertNil(engine.ingest(speedKmh: 0, at: 10.0))
        XCTAssertEqual(engine.phase, .ready)

        // 起步触发计时
        XCTAssertNil(engine.ingest(speedKmh: 10.5, at: 10.1))
        XCTAssertEqual(engine.phase, .running)

        // 线性跨越 100 km/h
        XCTAssertNil(engine.ingest(speedKmh: 90, at: 13.0))
        XCTAssertNil(engine.ingest(speedKmh: 110, at: 13.2))
        XCTAssertNotNil(engine.time0To100)
        XCTAssertNil(engine.time0To150)

        // 跨越 150 km/h
        XCTAssertNil(engine.ingest(speedKmh: 160, at: 16.5))
        XCTAssertNotNil(engine.time0To150)
        XCTAssertNil(engine.time0To200)

        // 跨越 200 km/h 自动结束并返回完整成绩单
        let record = engine.ingest(speedKmh: 205, at: 21.0)
        XCTAssertEqual(engine.phase, .finished)
        XCTAssertNotNil(record)
        XCTAssertNotNil(record?.time0To100)
        XCTAssertNotNil(record?.time0To150)
        XCTAssertNotNil(record?.time0To200)
    }

    func testAutoFinishesWhenDeceleratingAfter100() {
        var engine = AccelerationEngine()
        engine.ingest(speedKmh: 0, at: 0)
        engine.ingest(speedKmh: 20, at: 0.5)
        engine.ingest(speedKmh: 108, at: 4.0)
        XCTAssertEqual(engine.phase, .running)
        XCTAssertNotNil(engine.time0To100)

        // 减速回落超过 15 km/h 自动定格 0-100 成绩
        let record = engine.ingest(speedKmh: 90, at: 4.5)
        XCTAssertEqual(engine.phase, .finished)
        XCTAssertNotNil(record?.time0To100)
        XCTAssertNil(record?.time0To150)
    }

    func testLinearInterpolationAccuracy() {
        let t = AccelerationEngine.interpolateCrossing(target: 100, t1: 4.0, v1: 95, t2: 4.2, v2: 105)
        XCTAssertEqual(t, 4.1, accuracy: 0.0001)
    }

    func testHandsFreeRepeatedZeroToHundredRuns() {
        var engine = AccelerationEngine()
        // 第 1 趟：0 -> 108 -> 减速到 90（自动保存第 1 条）
        engine.ingest(speedKmh: 0, at: 0)
        engine.ingest(speedKmh: 20, at: 0.5)
        engine.ingest(speedKmh: 108, at: 4.0)
        let first = engine.ingest(speedKmh: 90, at: 4.5)
        XCTAssertNotNil(first?.time0To100)
        XCTAssertEqual(engine.phase, .finished)
        XCTAssertFalse(engine.isReadyForNextLaunch)

        // 完全刹停：保留第 1 趟成绩显示，但自动就绪准备下一趟
        XCTAssertNil(engine.ingest(speedKmh: 0, at: 8.0))
        XCTAssertEqual(engine.phase, .finished)
        XCTAssertTrue(engine.isReadyForNextLaunch)
        XCTAssertNotNil(engine.time0To100)

        // 无需点击按钮，再次起步自动进入第 2 趟计时并保存第 2 条
        XCTAssertNil(engine.ingest(speedKmh: 15, at: 10.0))
        XCTAssertEqual(engine.phase, .running)
        XCTAssertNil(engine.time0To100)
        XCTAssertNil(engine.ingest(speedKmh: 105, at: 13.5))
        let second = engine.ingest(speedKmh: 85, at: 14.0)
        XCTAssertNotNil(second?.time0To100)
        XCTAssertEqual(engine.phase, .finished)
    }
}
