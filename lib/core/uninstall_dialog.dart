import 'package:flutter/material.dart';

import 'theme.dart';

class UninstallConfirmation {
  const UninstallConfirmation({required this.deleteData});

  final bool deleteData;
}

Future<UninstallConfirmation?> showUninstallPackageDialog(
  BuildContext context,
  String packageName,
) {
  var deleteData = false;
  return showDialog<UninstallConfirmation>(
    context: context,
    builder: (dialogContext) => StatefulBuilder(
      builder: (context, setState) => AlertDialog(
        title: Text('¿Desinstalar $packageName?'),
        content: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            CheckboxListTile(
              contentPadding: EdgeInsets.zero,
              controlAffinity: ListTileControlAffinity.leading,
              value: deleteData,
              onChanged: (value) => setState(() => deleteData = value ?? false),
              title: const Text('Borrar también los datos guardados'),
            ),
            const SizedBox(height: 4),
            Text(
              'Si borrás los datos guardados no se pueden recuperar.',
              style: TextStyle(
                color: Theme.of(context).colorScheme.error,
                fontSize: 13,
              ),
            ),
          ],
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(dialogContext).pop(),
            child: const Text('Cancelar'),
          ),
          FilledButton(
            style: FilledButton.styleFrom(
              backgroundColor: HubColors.err,
              foregroundColor: Colors.white,
            ),
            onPressed: () => Navigator.of(dialogContext).pop(
              UninstallConfirmation(deleteData: deleteData),
            ),
            child: const Text('Desinstalar'),
          ),
        ],
      ),
    ),
  );
}
