import SwiftData
import SwiftUI

struct TaskUndoBanner: View {
    @Environment(\.theme) private var theme
    @Environment(\.modelContext) private var modelContext
    @EnvironmentObject private var undoStore: TaskUndoStore
    @AppStorage("selected_family_member") private var selectedMemberRaw = FamilyMember.victor.rawValue
    @AppStorage(ConvexSyncService.lastSyncErrorKey) private var lastReadError = ""

    private var activeMember: FamilyMember {
        FamilyMember(rawValue: selectedMemberRaw) ?? .victor
    }

    /// Contract 7.2: Undo is a restore write, so it is locked off the tailnet.
    private var canUndo: Bool {
        ReadConnectionStatus.allowsWrite(lastReadError: lastReadError)
    }

    var body: some View {
        if let todo = undoStore.pending,
           let owner = todo.ownerMember,
           activeMember.canAccessTodo(ownedBy: owner)
        {
            HStack(spacing: 10) {
                Image(systemName: "trash")
                    .font(AppFont.icon(size: 14, weight: .bold))
                    .foregroundStyle(theme.danger)

                VStack(alignment: .leading, spacing: 2) {
                    Text("Task deleted")
                        .ledgerType(.rowPrimary)
                        .foregroundStyle(theme.text)
                    Text(todo.title)
                        .ledgerType(.body)
                        .foregroundStyle(theme.textMuted)
                        .lineLimit(1)
                    TailnetWriteLockNote()
                }

                Spacer()

                Button("Undo") {
                    // The store refuses too, so the combined accessibility
                    // action cannot get past the disabled button.
                    undoStore.restore(in: modelContext, writesAllowed: canUndo)
                }
                .ledgerType(.button)
                .foregroundStyle(canUndo ? theme.accent : theme.textFaint)
                .buttonStyle(.plain)
                .disabled(!canUndo)

                Button {
                    undoStore.dismiss()
                } label: {
                    Image(systemName: "xmark")
                        .font(AppFont.icon(size: 11, weight: .bold))
                        .foregroundStyle(theme.textMuted)
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Dismiss undo")
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 10)
            .background(theme.surface)
            .clipShape(RoundedRectangle(cornerRadius: 12))
            .overlay(
                RoundedRectangle(cornerRadius: 12)
                    .stroke(theme.danger.opacity(0.35), lineWidth: 1),
            )
            .shadow(color: Color.black.opacity(0.12), radius: 8, y: 4)
            .transition(.move(edge: .bottom).combined(with: .opacity))
            .ledgerAnimation(.chipAndNavigation, value: todo.id)
            .accessibilityElement(children: .combine)
            .accessibilityLabel(canUndo ? "Task deleted, undo" : "Task deleted. \(ReadConnectionStatus.writeLockNote)")
        }
    }
}
