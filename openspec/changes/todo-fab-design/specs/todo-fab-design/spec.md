## ADDED Requirements

### Requirement: [TFD-REQ-001] Unified FAB creation entry with desktop/mobile geometry
待办和自动任务各自可创建的列表页 SHALL 仅显示一个右下角 FAB；页头不重复显示“新建”。FAB SHALL 使用共享工厂与现有 `g2-fab` 设计令牌，桌面与手机端分别遵循既有创建流与 `--mpage-fab-clearance` 几何避让。

#### Scenario: [TFD-SCN-001] Single bottom-right FAB opens creation flow without overlapping list tail
- **WHEN** user opens the todo or scheduled-task list view on desktop or mobile
- **THEN** only one bottom-right FAB is shown without overlapping the last row and clicking it opens the creation flow
